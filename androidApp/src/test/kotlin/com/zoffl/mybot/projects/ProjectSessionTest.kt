package com.zoffl.mybot.projects

import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSessionTest {
    @Test
    fun scheduledWorkAllowsSteerAndStopButRejectsConcurrentSendAndClear() = runTest {
        val fixture = Fixture(testScheduler)
        val session = fixture.session
        val scheduled = backgroundScope.async { session.runScheduled("job", "Scheduled question") }
        try {
            runCurrent()
            assertEquals(1, session.state.value.scheduled)
            assertEquals("The conversation has queued work.", session.send(ChatPrompt("Another question", emptyList())).assertFailure())
            assertEquals("The conversation has queued work.", session.control(ChatControl.Clear).assertFailure())
            session.steer(ChatPrompt("Change direction", emptyList())).assertSuccess()
            assertEquals(1, fixture.commands.count { it == "steer" })

            val stopping = backgroundScope.async { session.control(ChatControl.Stop) }
            runCurrent()
            assertEquals(ChatControl.Stop, session.state.value.chat.pendingControl)
            assertEquals(1, fixture.commands.count { it == "abort" })
            stopping.cancelAndJoin()
        } finally {
            scheduled.cancelAndJoin()
            runCurrent()
            assertNull(session.state.value.chat.pendingControl)
            assertEquals(0, session.state.value.scheduled)
            session.retire().assertSuccess()
        }
    }

    @Test
    fun deletionRejectsWorkAndRecoveryCannotReopenARetiredSession() = runTest {
        val fixture = Fixture(testScheduler)
        val session = fixture.session
        session.markDeleting()
        session.open().assertFailure()
        session.steer(ChatPrompt("Cannot steer", emptyList())).assertFailure()
        session.send(ChatPrompt("Cannot send", emptyList())).assertFailure()
        session.runScheduled("deleting", "Cannot schedule").assertFailure()

        session.restore()
        session.open().assertSuccess()
        session.retire().assertSuccess()
        session.restore()

        assertEquals(SessionAvailability.Retired, session.state.value.availability)
        session.open().assertFailure()
        session.send(ChatPrompt("Cannot send", emptyList())).assertFailure()
        session.loadOlder().assertFailure()
        session.runScheduled("retired", "Cannot schedule").assertFailure()
    }

    @Test
    fun retiringReportsWorkerCloseFailureWithoutWaitingForUnloadedState() = runTest {
        val fixture = Fixture(testScheduler, Result.Failure("Could not close worker"))
        fixture.session.open().assertSuccess()
        runCurrent()

        assertEquals("Could not close worker", withTimeout(1_000) { fixture.session.retire() }.assertFailure())
        assertEquals(SessionAvailability.Retired, fixture.session.state.value.availability)
    }

    private class Fixture(scheduler: TestCoroutineScheduler, closeResult: Result<Unit, String> = Result.Success(Unit)) {
        val commands = mutableListOf<String>()
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val worker = AgentWorkerId("worker")
        private val events = Channel<JsonObject>(Channel.UNLIMITED)
        private val host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } returns Result.Success(worker)
            every { events(worker) } returns this@Fixture.events.receiveAsFlow()
            every { send(worker, any()) } answers {
                val command = appJson.decodeFromJsonElement(SessionCommand.serializer(), secondArg())
                commands.add(command.type)
                val data = when (command.type) {
                    "get_state", "get_messages", "clear" -> SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "")
                    "prompt", "steer" -> SessionResponseData(disposition = "accepted")
                    else -> null
                }
                if (data != null) {
                    val response = SessionEvent(id = command.id, type = "response", command = command.type, success = true, data = data)
                    check(this@Fixture.events.trySend(appJson.encodeToJsonElement(SessionEvent.serializer(), response).jsonObject).isSuccess)
                }
                if (command.type == "prompt") {
                    val busy = SessionResponseData(thinkingLevel = "off", isBusy = true, activity = "working", activityMessage = "")
                    val snapshot = SessionEvent(type = "snapshot", data = busy)
                    check(this@Fixture.events.trySend(appJson.encodeToJsonElement(SessionEvent.serializer(), snapshot).jsonObject).isSuccess)
                }
                Result.Success(Unit)
            }
            every { close(worker) } answers { this@Fixture.events.close(); Unit }
            coEvery { awaitClosed(worker) } returns closeResult
        }
        val session = ProjectSession(host, DeviceTestOwners(dispatcher).deviceControl, dispatcher,
            SessionLocation("session", "/workspace", ConversationOrigin.Scheduled))
    }
}
