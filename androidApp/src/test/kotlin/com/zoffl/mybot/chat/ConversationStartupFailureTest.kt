package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationSession

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationStartupFailureTest {
    private val reservations = AgentRuntimeReservations()
    @Test
    fun failedOrCancelledFactoryEndsStartupAndReleasesItsOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = DeviceTestOwners(dispatcher).deviceControl
        for (cancelled in listOf(false, true)) {
            val owner = CompletableDeferred<String>()
            val session = ConversationSession(deviceControl = deviceControl, reservations = reservations, ioDispatcher = dispatcher) { registered ->
                owner.complete(registered)
                if (cancelled) throw CancellationException("factory cancelled")
                Result.Failure("factory failed")
            }
            try {
                runCurrent()
                val failed = session.state.value
                assertEquals(ChatPhase.Failed, failed.phase)
                assertEquals(if (cancelled) "factory cancelled" else "factory failed", failed.error)
                assertEquals("invalid_owner", deviceControl.displayPolicy(owner.await()).assertFailure().code)
                assertFalse(session.send("prompt"))
                session.close()
                session.close()
                session.awaitClosed("unused-startup").assertSuccess()
            } finally { session.close() }
        }
    }
}
