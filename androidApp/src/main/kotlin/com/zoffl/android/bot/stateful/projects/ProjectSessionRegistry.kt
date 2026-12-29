package com.zoffl.android.bot.stateful.projects

import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import com.zoffl.android.bot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
    val deletingReservations: Map<String, ProjectChangeReservation> = emptyMap(),
)

data class SessionBackupReservation(val id: Long)

private fun withinDirectory(path: String, directory: String) = path == directory || path.startsWith("$directory/")

private fun deriveRegistryState(state: ProjectSessionRegistryState, backupActive: Boolean): ProjectSessionRegistryState =
    state.copy(
        closing = state.phase == RegistryPhase.Closing,
        available = state.phase == RegistryPhase.Available && !backupActive,
        deleting = state.deletingReservations.keys,
    )

class ProjectSessionRegistry(
    private val host: AgentHostGateway,
    private val device: AndroidDeviceControl,
    private val store: ProjectStore,
    private val dispatchers: AppDispatchers,
    private val lock: ProjectLock,
    private val visibility: AppVisibility,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val gate = Mutex()
    private val stateLock = Any()

    private val entries = mutableMapOf<String, ProjectSession>()
    private val entryObservers = mutableMapOf<String, List<Job>>()
    private val openViewers = mutableMapOf<String, MutableSet<String>>()
    private val backupReservations = mutableMapOf<Long, List<ProjectSession>>()

    init {
        scope.launch {
            visibility.state.map { it.visible }.distinctUntilChanged().collect {
                syncActiveViewers()
            }
        }
    }

    fun setViewerOpen(cwd: String, ownerId: String, open: Boolean) {
        val target = synchronized(stateLock) {
            val viewers = openViewers.getOrPut(cwd) { mutableSetOf() }
            if (open) viewers.add(ownerId) else viewers.remove(ownerId)
            if (viewers.isEmpty()) openViewers.remove(cwd)
            entries[cwd]?.let { it to isActiveViewerLocked(cwd) }
        }
        target?.let { [session, active] -> session.setActiveViewer(active) }
    }

    private fun isActiveViewerLocked(cwd: String): Boolean =
        visibility.state.value.visible && !openViewers[cwd].isNullOrEmpty()

    private fun syncActiveViewers() {
        val updates = synchronized(stateLock) {
            entries.map { [cwd, session] -> session to isActiveViewerLocked(cwd) }
        }
        updates.forEach { [session, active] -> session.setActiveViewer(active) }
    }

    private val stateful: Stateful<ProjectSessionRegistryState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = deriveRegistryState(ProjectSessionRegistryState(), lock.state.value.backupActive),
        reduce = { lockState -> deriveRegistryState(this, lockState.backupActive) },
        combined = lock.state,
    )
    val state: StateFlow<ProjectSessionRegistryState> = stateful.state
    private val mutableRejected = MutableSharedFlow<Pair<String, ChatPrompt>>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val rejectedPrompts: Flow<Pair<String, ChatPrompt>> = mutableRejected.asSharedFlow()

    private fun updateState(transform: ProjectSessionRegistryState.() -> ProjectSessionRegistryState) {
        val backupActive = lock.state.value.backupActive
        stateful.update { deriveRegistryState(transform(), backupActive) }
    }

    fun context(cwd: String): Result<ProjectSession, String> = synchronized(stateLock) {
        entries[cwd]?.let { Result.Success(it) } ?: Result.Failure("The conversation is unavailable.")
    }

    fun acceptsDirectory(cwd: String): Boolean {
        val current = state.value
        return current.phase == RegistryPhase.Available && !lock.state.value.backupActive &&
            current.deletingReservations.keys.none { withinDirectory(cwd, it) }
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
        val id = UUID.randomUUID().mostSignificantBits
        synchronized(stateLock) { backupReservations[id] = reserved }
        return Result.Success(SessionBackupReservation(id))
    }

    fun releaseAllForBackup(reservation: SessionBackupReservation) {
        val reserved = synchronized(stateLock) { backupReservations.remove(reservation.id) }.orEmpty()
        reserved.forEach { session ->
            captureResult("Release session backup.") { session.releaseBackup() }.handleFailure { log { it } }
        }
    }

    suspend fun activate(): Result<Unit, String> {
        val change = lock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            gate.withLock {
                if (state.value.phase == RegistryPhase.Closing) return@withLock Result.Failure("Conversations are closing.")
                synchronized(stateLock) { entries.values.toList() }.forEach { it.resumeAdmission() }
                updateState { copy(phase = RegistryPhase.Available) }
                Result.Success(Unit)
            }
        } finally {
            lock.releaseProjectChange(change)
        }
    }

    suspend fun resolve(location: SessionLocation): Result<ProjectSession, String> {
        val change = lock.reserveProjectChange().getOrElse { return Result.Failure("The conversation is unavailable.") }
        return try {
            gate.withLock { resolveLocked(location) }
        } finally {
            lock.releaseProjectChange(change)
        }
    }

    private fun resolveLocked(location: SessionLocation): Result<ProjectSession, String> {
        val current = state.value
        if (isLocationUnavailable(current, location.cwd)) return Result.Failure("The conversation is unavailable.")
        synchronized(stateLock) { entries[location.cwd] }?.let { return Result.Success(it) }
        if (hasSessionInOtherFolder(current, location.id)) {
            return Result.Failure("The conversation belongs to a different folder.")
        }
        return Result.Success(createAndRegisterEntry(location))
    }

    private fun isLocationUnavailable(current: ProjectSessionRegistryState, cwd: String): Boolean =
        current.phase != RegistryPhase.Available ||
            current.deletingReservations.keys.any { withinDirectory(cwd, it) }

    private fun hasSessionInOtherFolder(current: ProjectSessionRegistryState, id: String): Boolean =
        current.sessions.values.any { it.id == id }

    private fun createAndRegisterEntry(location: SessionLocation): ProjectSession {
        val entry = ProjectSession(host, device, store, dispatchers, location)
        val activeViewer = synchronized(stateLock) {
            entries[location.cwd] = entry
            updateState { copy(sessions = sessions + (location.cwd to entry.state.value)) }
            entryObservers[location.cwd] = listOf(
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    entry.state.collect { s ->
                        synchronized(stateLock) {
                            if (entries[location.cwd] === entry) {
                                updateState { copy(sessions = sessions + (location.cwd to s)) }
                            }
                        }
                    }
                },
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    entry.rejectedPrompts.collect { prompt -> mutableRejected.tryEmit(location.cwd to prompt) }
                },
            )
            isActiveViewerLocked(location.cwd)
        }
        entry.setActiveViewer(activeViewer)
        return entry
    }

    suspend fun beginDeletion(cwd: String): Result<Unit, String> =
        when (val change = lock.reserveProjectChange()) {
            is Result.Failure -> change
            is Result.Success -> beginDeletionWithReservation(cwd, change.value)
        }

    private suspend fun beginDeletionWithReservation(cwd: String, change: ProjectChangeReservation): Result<Unit, String> {
        var retained = false
        return try {
            gate.withLock { beginDeletionLocked(cwd, change) { retained = true } }
        } finally {
            if (!retained) lock.releaseProjectChange(change)
        }
    }

    private suspend fun beginDeletionLocked(
        cwd: String,
        change: ProjectChangeReservation,
        onRetained: () -> Unit,
    ): Result<Unit, String> {
        if (isDeletionBlocked(state.value, cwd)) return Result.Failure("The project is unavailable.")
        updateState { copy(deletingReservations = deletingReservations + (cwd to change)) }
        onRetained()
        return markSessionsDeleting(cwd, change)
    }

    private fun isDeletionBlocked(current: ProjectSessionRegistryState, cwd: String): Boolean =
        current.phase != RegistryPhase.Available || hasOverlappingDeletion(current.deletingReservations.keys, cwd)

    private fun hasOverlappingDeletion(deleting: Set<String>, cwd: String): Boolean {
        for (existing in deleting) {
            if (withinDirectory(cwd, existing) || withinDirectory(existing, cwd)) return true
        }
        return false
    }

    private suspend fun markSessionsDeleting(cwd: String, change: ProjectChangeReservation): Result<Unit, String> {
        var complete = false
        try {
            markAllDeleting(cwd)
            complete = true
            return Result.Success(Unit)
        } finally {
            if (!complete) rollbackDeletionReservation(cwd, change)
        }
    }

    private suspend fun markAllDeleting(cwd: String) {
        for (session in affectedSessions(cwd)) session.markDeleting()
    }

    private suspend fun rollbackDeletionReservation(cwd: String, change: ProjectChangeReservation) {
        withContext(NonCancellable) {
            for (session in affectedSessions(cwd)) session.restore()
            updateState { copy(deletingReservations = deletingReservations - cwd) }
            lock.releaseProjectChange(change)
        }
    }

    suspend fun closeDirectory(cwd: String): Result<Unit, String> {
        val affected = gate.withLock { affectedSessions(cwd) }
        var failure: String? = null
        for (session in affected) session.unload().getOrElse { if (failure == null) failure = it }
        return failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
    }

    suspend fun finishDeletion(cwd: String): Result<Unit, String> = gate.withLock {
        val change = state.value.deletingReservations[cwd] ?: return@withLock Result.Failure("The project is not being deleted.")
        val affected = affectedEntries(cwd)
        var failure: String? = null
        for ([_, session] in affected) session.retire().getOrElse { if (failure == null) failure = it }
        withContext(NonCancellable) {
            synchronized(stateLock) {
                val removedDirs = affected.map { it.first }
                affected.forEach { [dir, _] ->
                    entries.remove(dir)
                    entryObservers.remove(dir)?.forEach { it.cancel() }
                }
                updateState {
                    copy(
                        sessions = sessions - removedDirs.toSet(),
                        deletingReservations = deletingReservations - cwd,
                    )
                }
            }
            lock.releaseProjectChange(change)
        }
        failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
    }

    suspend fun cancelDeletion(cwd: String) = gate.withLock {
        val change = state.value.deletingReservations[cwd] ?: return@withLock
        withContext(NonCancellable) {
            affectedSessions(cwd).forEach { it.restore() }
            updateState { copy(deletingReservations = deletingReservations - cwd) }
            lock.releaseProjectChange(change)
        }
    }

    suspend fun unloadAll(): Result<Unit, String> {
        var result: Result<Unit, String>? = null
        loop@ while (result == null) {
            lock.state.first { !it.backupActive }
            val change = lock.reserveProjectChange().getOrElse { continue@loop }
            result = try {
                gate.withLock { unloadSessions() }
            } finally {
                withContext(NonCancellable) { lock.releaseProjectChange(change) }
            }
        }
        return result
    }

    private suspend fun unloadSessions(): Result<Unit, String> {
        updateState { copy(phase = RegistryPhase.Closing) }
        var failure: String? = null
        try {
            val all = synchronized(stateLock) { entries.values.toList() }
            all.forEach { it.suspendAdmission() }
            for (session in all) session.unload().getOrElse { if (failure == null) failure = it }
        } finally {
            withContext(NonCancellable) {
                updateState { copy(phase = RegistryPhase.Suspended) }
            }
        }
        return failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
    }

    private fun affectedEntries(cwd: String): List<Pair<String, ProjectSession>> = synchronized(stateLock) {
        entries.entries.filter { withinDirectory(it.key, cwd) }.map { it.key to it.value }
    }

    private fun affectedSessions(cwd: String): List<ProjectSession> = affectedEntries(cwd).map { it.second }
}
