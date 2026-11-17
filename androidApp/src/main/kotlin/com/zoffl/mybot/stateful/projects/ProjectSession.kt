package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.schedule.PromptDispatch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

data class ProjectSessionState(
    val id: String,
    val cwd: String,
    val chat: ChatState = ChatState(phase = ChatPhase.NotStarted, sessionId = id),
    val activity: ChatPhase? = null,
    val scheduled: Int = 0,
    val pending: Boolean = false,
)

private fun projectSessionState(location: SessionLocation, conversation: ConversationLifecycleState, access: SessionAccessState) =
    ProjectSessionState(location.id, location.cwd, conversation.chat, conversation.activity, access.scheduled, conversation.pending)

class ProjectSession(
    private val location: SessionLocation,
    private val conversation: ConversationLifecycle,
    private val access: SessionAccess,
    dispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    val state: StateFlow<ProjectSessionState> = combine(conversation.state, access.state) { chat, admission ->
        projectSessionState(location, chat, admission)
    }.stateIn(scope, SharingStarted.Eagerly, projectSessionState(location, conversation.state.value, access.state.value))

    private suspend fun awaitPublished() {
        conversation.awaitPublished()
        combine(state, conversation.state, access.state) { published, chat, admission ->
            admission.availability == SessionAvailability.Retired || published == projectSessionState(location, chat, admission)
        }.first { it }
    }

    suspend fun open(): Result<ConversationSession, String> = conversation.open()

    suspend fun awaitIdle() = conversation.awaitIdle()

    suspend fun fail(message: String) = conversation.fail(message)

    suspend fun send(prompt: String, images: List<ChatImage>): Boolean = conversation.send(prompt, images)
    suspend fun steer(prompt: String, images: List<ChatImage>): Boolean = conversation.steer(prompt, images)

    suspend fun control(action: ChatControl): Boolean = conversation.control(action)

    suspend fun loadOlder() = conversation.loadOlder()

    suspend fun acquireScheduled(job: Job): Result<Unit, String> = access.acquireScheduled(job)

    suspend fun releaseScheduled(job: Job) = access.releaseScheduled(job)

    suspend fun <T> withScheduledTurn(action: suspend (ScheduledTurn) -> Result<T, String>): Result<T, String> =
        access.withTurn {
            val turn = ScheduledTurn()
            try { action(turn) }
            finally { turn.finish() }
        }

    inner class ScheduledTurn {
        private var opened: ConversationSession? = null
        private var cleared: ConversationSession? = null

        suspend fun open(): Result<ConversationSession, String> {
            val result = conversation.openScheduled()
            if (result is Result.Success) opened = result.value
            return result
        }

        suspend fun submit(opened: ConversationSession, prompt: String, dispatch: PromptDispatch): Result<Boolean, String> {
            if (cleared !== opened) {
                if (!conversation.clearScheduled(opened).getOrElse { return Result.Failure(it) }) return Result.Success(false)
                cleared = opened
            }
            val result = conversation.submitScheduled(opened, prompt, dispatch)
            if (result is Result.Success && result.value) {
                withContext(NonCancellable) { awaitPublished() }
            }
            return result
        }

        suspend fun finish(): Unit = withContext(NonCancellable) {
            val owned = opened
            opened = null
            val closing = conversation.finishScheduled(owned)
            if (closing != null) closing.awaitClosed(location.id).handleFailure { conversation.reportCloseFailure(closing, it) }
            awaitPublished()
        }
    }

    suspend fun providerContext(): ProviderContext = ProviderContext(location.id, location.cwd, conversation.model())

    suspend fun prepareBackup(): Boolean = conversation.prepareBackup()

    suspend fun finishBackup() = access.finishBackup()

    suspend fun markDeleting() = access.markDeleting()

    suspend fun unloadForDeletion(): ConversationSession? = conversation.unloadForDeletion()

    suspend fun unload(): Result<Unit, String> = conversation.unload().also { awaitPublished() }

    suspend fun restore() = access.restore()

    suspend fun retire() {
        conversation.retire()
        scope.cancel()
    }
}
