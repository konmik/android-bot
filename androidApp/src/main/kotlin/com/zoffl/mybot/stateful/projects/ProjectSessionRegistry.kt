package com.zoffl.mybot.stateful.projects

import android.util.Log
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class RegistryPhase { Available, Closing, Suspended }

data class ProjectSessionRegistryState(
    val sessions: Map<String, ProjectSessionState> = emptyMap(),
    val phase: RegistryPhase = RegistryPhase.Available,
    val closing: Boolean = false,
    val available: Boolean = true,
    val deleting: Set<String> = emptySet(),
)

data class SessionBackupReservation(val id: Long)

private fun withinDirectory(path: String, directory: String) = path == directory || path.startsWith("$directory/")

class ProjectSessionRegistry(
    private val host: AgentHostGateway,
    private val device: AndroidDeviceControl,
    private val store: ProjectStore,
    private val dispatcher: CoroutineDispatcher,
    private val lock: ProjectLock,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()
    private val stateLock = Any()
    private val sequence = AtomicLong(0L)

    private val entries = mutableMapOf<String, ProjectSession>()
    private val entryObservers = mutableMapOf<String, List<Job>>()
    private val sessionStates = mutableMapOf<String, ProjectSessionState>()
    private val deletingReservations = mutableMapOf<String, ProjectChangeReservation>()
    private val backupReservations = mutableMapOf<Long, List<ProjectSession>>()
    private var phase = RegistryPhase.Available
    private var backupActive = lock.state.value.backupActive

    private val mutableState = MutableStateFlow(buildState())
    val state: StateFlow<ProjectSessionRegistryState> = mutableState.asStateFlow()
    private val mutableRejected = MutableSharedFlow<Pair<String, ChatPrompt>>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val rejectedPrompts: Flow<Pair<String, ChatPrompt>> = mutableRejected.asSharedFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            lock.state.collect { lockState ->
                synchronized(stateLock) { backupActive = lockState.backupActive }
                publish()
            }
        }
    }

    private fun buildState(): ProjectSessionRegistryState = synchronized(stateLock) {
        ProjectSessionRegistryState(
            sessions = sessionStates.toMap(),
            phase = phase,
            closing = phase == RegistryPhase.Closing,
            available = phase == RegistryPhase.Available && !backupActive,
            deleting = deletingReservations.keys.toSet(),
        )
    }

    private fun publish() {
        val next = buildState()
        mutableState.update { next }
    }

    fun context(cwd: String): Result<ProjectSession, String> = synchronized(stateLock) {
        entries[cwd]?.let { Result.Success(it) } ?: Result.Failure("The conversation is unavailable.")
    }

    fun acceptsDirectory(cwd: String): Boolean = synchronized(stateLock) {
        phase == RegistryPhase.Available && !backupActive && deletingReservations.keys.none { withinDirectory(cwd, it) }
    }

    fun reserveAllForBackup(): Result<SessionBackupReservation, String> {
        val snapshot = synchronized(stateLock) { entries.values.toList() }
        val reserved = mutableListOf<ProjectSession>()
        for (session in snapshot) {
            if (!session.reserveBackup()) {
                reserved.forEach { captureResult("Release backup.") { it.releaseBackup() } }
                return Result.Failure("Bot work is running.")
            }
            reserved.add(session)
        }
        val id = sequence.incrementAndGet()
        synchronized(stateLock) { backupReservations[id] = reserved }
        return Result.Success(SessionBackupReservation(id))
    }

    fun releaseAllForBackup(reservation: SessionBackupReservation) {
        val reserved = synchronized(stateLock) { backupReservations.remove(reservation.id) }.orEmpty()
        reserved.forEach { session ->
            captureResult("Release session backup.") { session.releaseBackup() }.handleFailure { Log.w("ProjectRegistry", it) }
        }
    }

    suspend fun activate(): Result<Unit, String> {
        val change = lock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            gate.withLock {
                if (synchronized(stateLock) { phase == RegistryPhase.Closing }) return@withLock Result.Failure("Conversations are closing.")
                synchronized(stateLock) { entries.values.toList() }.forEach { it.resumeAdmission() }
                synchronized(stateLock) { phase = RegistryPhase.Available }
                publish()
                Result.Success(Unit)
            }
        } finally {
            lock.releaseProjectChange(change)
        }
    }

    suspend fun resolve(location: SessionLocation): Result<ProjectSession, String> {
        val change = lock.reserveProjectChange().getOrElse { return Result.Failure("The conversation is unavailable.") }
        return try {
            gate.withLock {
                val unavailable = synchronized(stateLock) {
                    phase != RegistryPhase.Available || deletingReservations.keys.any { withinDirectory(location.cwd, it) }
                }
                if (unavailable) return@withLock Result.Failure("The conversation is unavailable.")
                synchronized(stateLock) { entries[location.cwd] }?.let { return@withLock Result.Success(it) }
                val idConflict = synchronized(stateLock) { sessionStates.values.any { it.id == location.id } }
                if (idConflict) return@withLock Result.Failure("The conversation belongs to a different folder.")
                val entry = ProjectSession(host, device, store, dispatcher, location)
                synchronized(stateLock) {
                    entries[location.cwd] = entry
                    sessionStates[location.cwd] = entry.state.value
                    entryObservers[location.cwd] = listOf(
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            entry.state.collect { s ->
                                synchronized(stateLock) { if (entries[location.cwd] === entry) sessionStates[location.cwd] = s }
                                publish()
                            }
                        },
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            entry.rejectedPrompts.collect { prompt -> mutableRejected.tryEmit(location.cwd to prompt) }
                        },
                    )
                }
                publish()
                Result.Success(entry)
            }
        } finally {
            lock.releaseProjectChange(change)
        }
    }

    suspend fun beginDeletion(cwd: String): Result<Unit, String> {
        val change = lock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        var retained = false
        return try {
            gate.withLock {
                val blocked = synchronized(stateLock) {
                    phase != RegistryPhase.Available || deletingReservations.keys.any { withinDirectory(cwd, it) || withinDirectory(it, cwd) }
                }
                if (blocked) return@withLock Result.Failure("The project is unavailable.")
                synchronized(stateLock) { deletingReservations[cwd] = change }
                publish()
                retained = true
                var complete = false
                try {
                    affectedSessions(cwd).forEach { it.markDeleting() }
                    complete = true
                    Result.Success(Unit)
                } finally {
                    if (!complete) withContext(NonCancellable) {
                        affectedSessions(cwd).forEach { it.restore() }
                        synchronized(stateLock) { deletingReservations.remove(cwd) }
                        publish()
                        lock.releaseProjectChange(change)
                    }
                }
            }
        } finally {
            if (!retained) lock.releaseProjectChange(change)
        }
    }

    suspend fun closeDirectory(cwd: String): Result<Unit, String> {
        val affected = gate.withLock { affectedSessions(cwd) }
        var failure: String? = null
        for (session in affected) session.unload().getOrElse { if (failure == null) failure = it }
        return failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
    }

    suspend fun finishDeletion(cwd: String): Result<Unit, String> = gate.withLock {
        val change = synchronized(stateLock) { deletingReservations[cwd] } ?: return@withLock Result.Failure("The project is not being deleted.")
        val affected = affectedEntries(cwd)
        var failure: String? = null
        for ((_, session) in affected) session.retire().getOrElse { if (failure == null) failure = it }
        withContext(NonCancellable) {
            synchronized(stateLock) {
                affected.forEach { (dir, _) ->
                    entries.remove(dir)
                    sessionStates.remove(dir)
                    entryObservers.remove(dir)?.forEach { it.cancel() }
                }
                deletingReservations.remove(cwd)
            }
            publish()
            lock.releaseProjectChange(change)
        }
        failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
    }

    suspend fun cancelDeletion(cwd: String) = gate.withLock {
        val change = synchronized(stateLock) { deletingReservations[cwd] } ?: return@withLock
        withContext(NonCancellable) {
            affectedSessions(cwd).forEach { it.restore() }
            synchronized(stateLock) { deletingReservations.remove(cwd) }
            publish()
            lock.releaseProjectChange(change)
        }
    }

    suspend fun unloadAll(): Result<Unit, String> {
        var result: Result<Unit, String>? = null
        while (result == null) {
            lock.state.first { !it.backupActive }
            val change = lock.reserveProjectChange().getOrElse { continue }
            result = try {
                gate.withLock { unloadSessions() }
            } finally {
                withContext(NonCancellable) { lock.releaseProjectChange(change) }
            }
        }
        return result
    }

    private suspend fun unloadSessions(): Result<Unit, String> {
        synchronized(stateLock) { phase = RegistryPhase.Closing }
        publish()
        var failure: String? = null
        try {
            val all = synchronized(stateLock) { entries.values.toList() }
            all.forEach { it.suspendAdmission() }
            for (session in all) session.unload().getOrElse { if (failure == null) failure = it }
        } finally {
            withContext(NonCancellable) {
                synchronized(stateLock) { phase = RegistryPhase.Suspended }
                publish()
            }
        }
        return failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
    }

    private fun affectedEntries(cwd: String): List<Pair<String, ProjectSession>> = synchronized(stateLock) {
        entries.entries.filter { withinDirectory(it.key, cwd) }.map { it.key to it.value }
    }

    private fun affectedSessions(cwd: String): List<ProjectSession> = affectedEntries(cwd).map { it.second }
}
