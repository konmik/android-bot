package com.zoffl.mybot.projects

import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.chat.ConversationState
import com.zoffl.mybot.stateful.projects.ConversationLifecycle
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import com.zoffl.mybot.stateful.projects.SessionAccess
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationControlLifecycleTest {
    @Test
    fun scheduledCleanupDoesNotRetainAClosedSessionsPendingControl() = runTest {
        val native = MutableStateFlow(ConversationState(chat = ChatState(phase = ChatPhase.Ready)))
        val session = mockk<ConversationSession> {
            every { state } returns native
            every { close() } answers { native.value = native.value.copy(chat = native.value.chat.copy(pendingControl = null)) }
            coEvery { awaitClosed("session") } returns Result.Success(Unit)
            coEvery { control(ChatControl.Stop) } coAnswers {
                native.value = native.value.copy(chat = native.value.chat.copy(pendingControl = ChatControl.Stop))
                awaitCancellation()
            }
        }
        val factory = mockk<ConversationSessionFactory> { every { this@mockk.invoke(any()) } returns session }
        val access = SessionAccess()
        val job = Job()
        val lifecycle = ConversationLifecycle(SessionLocation("session", null, "/workspace", ConversationOrigin.Scheduled), factory, access, StandardTestDispatcher(testScheduler))
        try {
            lifecycle.open().assertSuccess()
            access.acquireScheduled(job).assertSuccess()
            native.value = native.value.copy(chat = native.value.chat.copy(phase = ChatPhase.Responding, agentBusy = true))
            val stopping = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { lifecycle.control(ChatControl.Stop) }
            runCurrent()
            assertEquals(ChatControl.Stop, lifecycle.state.value.chat.pendingControl)
            stopping.cancelAndJoin()
            assertEquals(session, lifecycle.finishScheduled(session))
            runCurrent()
            assertNull(lifecycle.state.value.chat.pendingControl)
            assertEquals(ChatPhase.Ready, lifecycle.state.value.chat.phase)
        } finally {
            access.releaseScheduled(job)
            job.cancel()
            lifecycle.retire()
        }
    }
}
