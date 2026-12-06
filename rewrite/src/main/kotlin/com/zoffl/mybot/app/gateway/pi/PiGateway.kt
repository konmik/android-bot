package com.zoffl.mybot.app.gateway.pi

import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.getOrElse
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface PiSessionEvent {
    data class Ready(val session: PiSessionState) : PiSessionEvent
    data class OpenFailed(val error: String) : PiSessionEvent
    data class Disconnected(val error: String, val session: PiSessionState? = null) : PiSessionEvent
}

data class PiSessionState(
    val messages: List<PiMessage> = emptyList(),
    val isBusy: Boolean = false,
    val prompt: PiPromptState? = null,
)

sealed interface PiPromptState {
    data object Running : PiPromptState
    data object Stopping : PiPromptState
    data class Finished(val error: String? = null) : PiPromptState
}

sealed interface PiMessageRole {
    data object User : PiMessageRole
    data object Assistant : PiMessageRole
    data object System : PiMessageRole
    data class ToolResult(val toolName: String?) : PiMessageRole
    data object Other : PiMessageRole
}

sealed interface PiMessagePart {
    data class Text(val text: String) : PiMessagePart
    data class ToolCall(val name: String) : PiMessagePart
    data object Image : PiMessagePart
}

data class PiMessage(
    val role: PiMessageRole,
    val parts: List<PiMessagePart>,
    val errorMessage: String? = null,
)

private data class GatewayState(
    val connectionError: String? = null,
    val sessions: Map<String, PiRawSession> = emptyMap(),
    val observers: Map<String, Int> = emptyMap(),
    val openedDirectories: Set<String> = emptySet(),
    val closingDirectories: Set<String> = emptySet(),
)

class PiGateway(
    private val commands: PiCommandClient,
    dispatchers: AppDispatchers,
) {
    private val state = MutableStateFlow(GatewayState())
    private val directoryLocks = ConcurrentHashMap<String, Mutex>()
    private val scope = CoroutineScope(Job() + dispatchers.io)

    init {
        scope.launch { observeUpdates() }
    }

    fun observeSession(workingDirectory: String): Flow<PiSessionEvent> = flow {
        waitUntilRegistered(workingDirectory)
        try {
            val openResult = withDirectoryLock(workingDirectory) { ensureDirectorySessionOpen(workingDirectory) }
            emitAll(state.mapNotNull { it.toSessionEvent(workingDirectory, openResult) }.distinctUntilChanged())
        } finally {
            withContext(NonCancellable) { unregisterAndScheduleClose(workingDirectory) }
        }
    }

    suspend fun startPrompt(workingDirectory: String, message: String): Result<Unit, String> {
        val current = state.first { workingDirectory !in it.closingDirectories || it.connectionError != null }
        current.connectionError?.let { return Result.Failure(it) }
        return commands.startPrompt(workingDirectory, message)
    }

    suspend fun cancelPrompt(workingDirectory: String): Result<Unit, String> {
        val activePromptId = state.value.sessions[workingDirectory]?.prompt.activePromptId()
            ?: return Result.Success(Unit)
        return commands.cancelPrompt(workingDirectory, activePromptId)
    }

    private suspend fun waitUntilRegistered(workingDirectory: String) {
        while (true) {
            state.first { workingDirectory !in it.closingDirectories || it.connectionError != null }
            val registered = withDirectoryLock(workingDirectory) { tryRegister(workingDirectory) }
            if (registered) return
        }
    }

    private fun tryRegister(workingDirectory: String): Boolean {
        if (workingDirectory in state.value.closingDirectories) return false
        state.update { it.withObserver(workingDirectory) }
        return true
    }

    private suspend fun ensureDirectorySessionOpen(workingDirectory: String): Result<Unit, String> {
        val current = state.value
        return when {
            current.connectionError != null -> Result.Failure(current.connectionError)
            workingDirectory in current.sessions -> Result.Success(Unit)
            else -> commands.awaitReady().flatMap { openSession(workingDirectory) }
        }
    }

    private suspend fun openSession(workingDirectory: String): Result<Unit, String> {
        state.update { it.copy(openedDirectories = it.openedDirectories + workingDirectory) }
        val raw = commands.getState(workingDirectory).getOrElse { return Result.Failure(it) }
        state.update { it.withInitialSession(workingDirectory, raw) }
        return Result.Success(Unit)
    }

    private fun unregisterAndScheduleClose(workingDirectory: String) {
        val previous = state.getAndUpdate { it.withoutObserver(workingDirectory) }
        if (previous.shouldScheduleClose(workingDirectory)) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                closeSessionInOwnerScope(workingDirectory)
            }
        }
    }

    private suspend fun closeSessionInOwnerScope(workingDirectory: String) {
        try {
            withDirectoryLock(workingDirectory) {
                val current = state.value
                if ((current.observers[workingDirectory] ?: 0) == 0 && current.connectionError == null) {
                    commands.closeSession(workingDirectory)
                }
            }
        } finally {
            state.update { it.copy(closingDirectories = it.closingDirectories - workingDirectory) }
        }
    }

    private suspend inline fun <T> withDirectoryLock(workingDirectory: String, action: () -> T): T =
        directoryLocks.computeIfAbsent(workingDirectory) { Mutex() }.withLock { action() }

    private suspend fun observeUpdates() {
        commands.observeUpdates().collect { update ->
            when (update) {
                is PiHostUpdate.Session -> state.update { it.withSessionUpdate(update) }
                is PiHostUpdate.StreamingMessage -> state.update { it.withStreamingMessage(update) }
                is PiHostUpdate.Disconnected -> markUnavailable(update.error)
            }
        }
    }

    private fun markUnavailable(error: String) {
        state.update { current ->
            if (current.connectionError != null) current
            else current.copy(
                connectionError = error,
                closingDirectories = emptySet(),
                sessions = current.sessions.mapValues { (_, session) -> session.withoutActivePrompt() },
            )
        }
        scope.cancel()
    }
}

private fun PiRawPrompt?.activePromptId(): String? = when (this) {
    is PiRawPrompt.Running -> id
    is PiRawPrompt.Stopping -> id
    else -> null
}

private fun PiRawPrompt.toPublic(): PiPromptState = when (this) {
    is PiRawPrompt.Running -> PiPromptState.Running
    is PiRawPrompt.Stopping -> PiPromptState.Stopping
    is PiRawPrompt.Finished -> PiPromptState.Finished(error)
}

private fun PiRawSession.toPublicState(): PiSessionState = PiSessionState(
    messages = if (partial != null) messages + partial else messages,
    isBusy = isBusy,
    prompt = prompt?.toPublic(),
)

private fun PiRawSession.withoutActivePrompt(): PiRawSession =
    copy(isBusy = false, prompt = prompt as? PiRawPrompt.Finished)

private fun GatewayState.withObserver(workingDirectory: String): GatewayState =
    copy(observers = observers + (workingDirectory to ((observers[workingDirectory] ?: 0) + 1)))

private fun GatewayState.withoutObserver(workingDirectory: String): GatewayState {
    val count = observers[workingDirectory] ?: 0
    if (count > 1) return copy(observers = observers + (workingDirectory to (count - 1)))
    val closing = if (shouldScheduleClose(workingDirectory)) {
        closingDirectories + workingDirectory
    } else {
        closingDirectories
    }
    return copy(
        observers = observers - workingDirectory,
        sessions = sessions - workingDirectory,
        openedDirectories = openedDirectories - workingDirectory,
        closingDirectories = closing,
    )
}

private fun GatewayState.hasHostSession(workingDirectory: String): Boolean =
    workingDirectory in openedDirectories || workingDirectory in sessions

private fun GatewayState.shouldScheduleClose(workingDirectory: String): Boolean =
    observers[workingDirectory] == 1 && hasHostSession(workingDirectory) && connectionError == null

private fun GatewayState.withSessionUpdate(update: PiHostUpdate.Session): GatewayState =
    if (observers[update.workingDirectory] == null || update.workingDirectory in closingDirectories) this
    else copy(sessions = sessions + (update.workingDirectory to update.session))

private fun GatewayState.withStreamingMessage(update: PiHostUpdate.StreamingMessage): GatewayState {
    val session = sessions[update.workingDirectory] ?: return this
    if (update.sessionId != session.sessionId || !session.isBusy) return this
    return copy(sessions = sessions + (update.workingDirectory to session.copy(partial = update.message)))
}

private fun GatewayState.withInitialSession(workingDirectory: String, raw: PiRawSession): GatewayState {
    if (observers[workingDirectory] == null || workingDirectory in sessions) return this
    return copy(sessions = sessions + (workingDirectory to raw))
}

private fun GatewayState.toSessionEvent(workingDirectory: String, openResult: Result<Unit, String>): PiSessionEvent? {
    val session = sessions[workingDirectory]?.toPublicState()
    return when {
        connectionError != null -> PiSessionEvent.Disconnected(connectionError, session)
        session != null -> PiSessionEvent.Ready(session)
        openResult is Result.Failure -> PiSessionEvent.OpenFailed(openResult.error)
        else -> null
    }
}
