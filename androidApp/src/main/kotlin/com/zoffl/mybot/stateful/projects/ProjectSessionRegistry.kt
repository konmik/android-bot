package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ProjectSessionRegistryState(
    val sessions: Map<String, ProjectSessionState> = emptyMap(),
    val closing: Boolean = false,
    val available: Boolean = true,
    val deleting: Set<String> = emptySet(),
)

private enum class RegistryPhase { Available, Closing, Suspended }

private data class RegistryLocalState(
    val phase: RegistryPhase = RegistryPhase.Available,
    val deleting: Map<String, ProjectChangeReservation> = emptyMap(),
)

private fun registryState(
    local: RegistryLocalState,
    sessions: Map<String, ProjectSessionState>,
    lock: ProjectLockState,
) = ProjectSessionRegistryState(
    sessions = sessions,
    closing = local.phase == RegistryPhase.Closing,
    available = local.phase == RegistryPhase.Available && !lock.backupActive,
    deleting = local.deleting.keys,
)

private fun withinDirectory(path: String, directory: String) = path == directory || path.startsWith("$directory/")

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSessionRegistry(
    private val host: AgentHostGateway,
    private val device: AndroidDeviceControl,
    private val store: ProjectStore,
    private val dispatcher: CoroutineDispatcher,
    private val lock: ProjectLock,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()
    private val entries = MutableStateFlow<Map<String, ProjectSession>>(emptyMap())
    private val local = MutableStateFlow(RegistryLocalState())
    private val observations = entries.flatMapLatest { current ->
        if (current.isEmpty()) flowOf(emptyMap())
        else combine(current.values.map { it.state }) { states -> states.associateBy { it.cwd } }
    }
    val state: StateFlow<ProjectSessionRegistryState> = combine(local, observations, lock.state, ::registryState)
        .stateIn(scope, SharingStarted.Eagerly, registryState(local.value, emptyMap(), lock.state.value))

    fun context(cwd: String): Result<ProjectSession, String> = entries.value[cwd]?.let { Result.Success(it) }
        ?: Result.Failure("The conversation is unavailable.")

    fun loadedSessions(): List<ProjectSession> = entries.value.values.toList()

    fun acceptsDirectory(cwd: String): Boolean = local.value.phase == RegistryPhase.Available &&
        !lock.state.value.backupActive &&
        local.value.deleting.keys.none { withinDirectory(cwd, it) }

    suspend fun activate(): Result<Unit, String> {
        val change = lock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            gate.withLock {
                if (local.value.phase == RegistryPhase.Closing) return@withLock Result.Failure("Conversations are closing.")
                entries.value.values.forEach { it.resumeAdmission() }
                local.value = local.value.copy(phase = RegistryPhase.Available)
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
                val current = local.value
                if (current.phase != RegistryPhase.Available || current.deleting.keys.any { withinDirectory(location.cwd, it) }) {
                    return@withLock Result.Failure("The conversation is unavailable.")
                }
                entries.value[location.cwd]?.let { return@withLock Result.Success(it) }
                if (entries.value.values.any { it.state.value.id == location.id }) {
                    return@withLock Result.Failure("The conversation belongs to a different folder.")
                }
                val entry = ProjectSession(host, device, store, dispatcher, location)
                entries.value = entries.value + (location.cwd to entry)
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
                val current = local.value
                if (current.phase != RegistryPhase.Available || current.deleting.keys.any { withinDirectory(cwd, it) || withinDirectory(it, cwd) }) {
                    return@withLock Result.Failure("The project is unavailable.")
                }
                local.value = current.copy(deleting = current.deleting + (cwd to change))
                retained = true
                var complete = false
                try {
                    entries.value.values.filter { withinDirectory(it.state.value.cwd, cwd) }.forEach { it.markDeleting() }
                    complete = true
                    Result.Success(Unit)
                } finally {
                    if (!complete) withContext(NonCancellable) {
                        entries.value.values.filter { withinDirectory(it.state.value.cwd, cwd) }.forEach { it.restore() }
                        local.value = local.value.copy(deleting = local.value.deleting - cwd)
                        lock.releaseProjectChange(change)
                    }
                }
            }
        } finally {
            if (!retained) lock.releaseProjectChange(change)
        }
    }

    suspend fun closeDirectory(cwd: String): Result<Unit, String> {
        val affected = gate.withLock { entries.value.values.filter { withinDirectory(it.state.value.cwd, cwd) } }
        var failure: String? = null
        for (session in affected) session.unload().getOrElse { if (failure == null) failure = it }
        return failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
    }

    suspend fun finishDeletion(cwd: String): Result<Unit, String> = withContext(NonCancellable) {
        gate.withLock {
            val change = local.value.deleting[cwd] ?: return@withLock Result.Failure("The project is not being deleted.")
            val affected = entries.value.values.filter { withinDirectory(it.state.value.cwd, cwd) }
            var failure: String? = null
            for (session in affected) session.retire().getOrElse { if (failure == null) failure = it }
            entries.value = entries.value - affected.map { it.state.value.cwd }.toSet()
            local.value = local.value.copy(deleting = local.value.deleting - cwd)
            lock.releaseProjectChange(change)
            failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
        }
    }

    suspend fun cancelDeletion(cwd: String) = withContext(NonCancellable) {
        gate.withLock {
            val change = local.value.deleting[cwd] ?: return@withLock
            entries.value.values.filter { withinDirectory(it.state.value.cwd, cwd) }.forEach { it.restore() }
            local.value = local.value.copy(deleting = local.value.deleting - cwd)
            lock.releaseProjectChange(change)
        }
    }

    suspend fun unloadAll(): Result<Unit, String> = withContext(NonCancellable) {
        var result: Result<Unit, String>? = null
        while (result == null) {
            lock.state.first { !it.backupActive }
            val change = lock.reserveProjectChange().getOrElse { continue }
            result = try {
                gate.withLock { unloadSessions() }
            } finally {
                lock.releaseProjectChange(change)
            }
        }
        result
    }

    private suspend fun unloadSessions(): Result<Unit, String> {
        local.value = local.value.copy(phase = RegistryPhase.Closing)
        var failure: String? = null
        try {
            entries.value.values.forEach { it.suspendAdmission() }
            for (session in entries.value.values) session.unload().getOrElse { if (failure == null) failure = it }
        } finally {
            local.value = local.value.copy(phase = RegistryPhase.Suspended)
        }
        state.first { !it.closing && !it.available && (failure != null || it.sessions.values.none { session -> session.loaded || session.closing || session.scheduled > 0 }) }
        return failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
    }
}
