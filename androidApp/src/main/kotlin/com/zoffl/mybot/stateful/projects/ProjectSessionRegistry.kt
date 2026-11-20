package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.gateway.chat.StoredChatImages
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

private class BackupReservation

private enum class RegistryPhase { Available, Closing, Suspended }

private data class RegistryLocalState(
    val phase: RegistryPhase = RegistryPhase.Available,
    val deleting: Set<String> = emptySet(),
    val backup: BackupReservation? = null,
) {
    val closing: Boolean get() = phase == RegistryPhase.Closing
    val available: Boolean get() = phase == RegistryPhase.Available
}

private fun registryState(local: RegistryLocalState, sessions: Map<String, ProjectSessionState>) =
    ProjectSessionRegistryState(sessions, local.closing, local.available, local.deleting)

private fun withinDirectory(path: String, directory: String) = path == directory || path.startsWith("$directory/")

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSessionRegistry(
    private val host: AgentHostGateway,
    private val deviceControl: AndroidDeviceControl,
    private val dispatcher: CoroutineDispatcher,
    private val images: StoredChatImages,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()
    private val entries = MutableStateFlow<Map<String, ProjectSession>>(emptyMap())
    private val local = MutableStateFlow(RegistryLocalState())
    private val observations = entries.flatMapLatest { current ->
        if (current.isEmpty()) flowOf(emptyMap())
        else combine(current.values.map { it.state }) { states -> states.associateBy { it.cwd } }
    }
    val state: StateFlow<ProjectSessionRegistryState> = combine(local, observations, ::registryState)
        .stateIn(scope, SharingStarted.Eagerly, registryState(local.value, emptyMap()))

    fun context(cwd: String): Result<ProjectSession, String> = entries.value[cwd]?.let { Result.Success(it) }
        ?: Result.Failure("The conversation is unavailable.")

    fun acceptsDirectory(cwd: String): Boolean = local.value.available && !local.value.closing &&
        local.value.deleting.none { withinDirectory(cwd, it) }

    suspend fun activate(): Result<Unit, String> = gate.withLock {
        if (local.value.closing) return@withLock Result.Failure("Conversations are closing.")
        entries.value.values.forEach { it.resumeAdmission() }
        local.value = local.value.copy(phase = RegistryPhase.Available)
        Result.Success(Unit)
    }

    suspend fun resolve(location: SessionLocation): Result<ProjectSession, String> = gate.withLock {
        val current = local.value
        if (!current.available || current.closing || current.deleting.any { withinDirectory(location.cwd, it) }) return@withLock Result.Failure("The conversation is unavailable.")
        entries.value[location.cwd]?.let { return@withLock Result.Success(it) }
        if (entries.value.values.any { it.state.value.id == location.id }) return@withLock Result.Failure("The conversation belongs to a different folder.")
        val entry = ProjectSession(host, deviceControl, dispatcher, location, images)
        entries.value = entries.value + (location.cwd to entry)
        Result.Success(entry)
    }

    suspend fun beginDeletion(cwd: String): Result<Unit, String> = gate.withLock {
        if (local.value.backup != null) return@withLock Result.Failure("A project backup is being captured.")
        if (!local.value.available || local.value.closing || local.value.deleting.any { withinDirectory(cwd, it) || withinDirectory(it, cwd) }) return@withLock Result.Failure("The project is unavailable.")
        local.value = local.value.copy(deleting = local.value.deleting + cwd)
        var complete = false
        try {
            entries.value.values.filter { withinDirectory(it.state.value.cwd, cwd) }.forEach { it.markDeleting() }
            complete = true
            Result.Success(Unit)
        } finally {
            if (!complete) withContext(NonCancellable) {
                entries.value.values.filter { withinDirectory(it.state.value.cwd, cwd) }.forEach { it.restore() }
                local.value = local.value.copy(deleting = local.value.deleting - cwd)
            }
        }
    }

    suspend fun captureBackup(capture: suspend () -> Result<Unit, String>): Result<Unit, String> {
        val reservation = BackupReservation()
        gate.withLock {
            val current = local.value
            if (current.closing || current.deleting.isNotEmpty() || current.backup != null) return Result.Failure("Projects are unavailable for backup.")
            local.value = current.copy(backup = reservation)
        }
        return try {
            capture()
        } finally {
            withContext(NonCancellable) {
                gate.withLock {
                    val current = local.value
                    if (current.backup === reservation) local.value = current.copy(backup = null)
                }
            }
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
            val affected = entries.value.values.filter { withinDirectory(it.state.value.cwd, cwd) }
            var failure: String? = null
            for (session in affected) session.retire().getOrElse { if (failure == null) failure = it }
            entries.value = entries.value - affected.map { it.state.value.cwd }.toSet()
            local.value = local.value.copy(deleting = local.value.deleting - cwd)
            failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
        }
    }

    suspend fun cancelDeletion(cwd: String) = withContext(NonCancellable) {
        gate.withLock {
            entries.value.values.filter { withinDirectory(it.state.value.cwd, cwd) }.forEach { it.restore() }
            local.value = local.value.copy(deleting = local.value.deleting - cwd)
        }
    }

    suspend fun unloadAll(): Result<Unit, String> = withContext(NonCancellable) {
        gate.withLock {
            local.value = local.value.copy(phase = RegistryPhase.Closing)
            var failure: String? = null
            try {
                entries.value.values.forEach { it.suspendAdmission() }
                for (session in entries.value.values) session.unload().getOrElse { if (failure == null) failure = it }
            } finally {
                local.value = local.value.copy(phase = RegistryPhase.Suspended)
            }
            state.first { !it.closing && !it.available && (failure != null || it.sessions.values.none { session -> session.loaded || session.closing || session.scheduled > 0 }) }
            failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
        }
    }
}
