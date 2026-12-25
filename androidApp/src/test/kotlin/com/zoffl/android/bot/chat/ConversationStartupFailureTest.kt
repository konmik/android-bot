package com.zoffl.android.bot.chat

import android.app.Application
import com.zoffl.android.bot.DeviceTestOwners
import com.zoffl.android.bot.fixtures.conversationSession
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.stateful.chat.data

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationStartupFailureTest {
    @Test
    fun aFactoryExceptionFailsStartupAndReleasesItsDeviceOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = DeviceTestOwners(dispatcher).deviceControl
        for (message in listOf("Workspace unavailable", null)) {
            var owner = ""
            val session = conversationSession(
                deviceControl = deviceControl,
                ioDispatcher = dispatcher,
                host = mockk<AgentHostGateway> {
                    coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                        owner = thirdArg()
                        throw IllegalStateException(message)
                    }
                },
            )
            try {
                session.open().assertSuccess()
                runCurrent()
                assertEquals(ChatPhase.Failed, chatPhaseOf(session.state.value.chat))
                assertEquals(UiText.Literal(message ?: "Could not start the session."), session.state.value.chat.data.error)
                assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
            } finally { session.retire() }
        }
    }

    @Test
    fun aFactoryFailureAfterCloseCannotPublishAnError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = DeviceTestOwners(dispatcher).deviceControl
        val released = CompletableDeferred<Unit>()
        var owner = ""
        val session = conversationSession(
            deviceControl = deviceControl,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
                coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                    owner = thirdArg()
                    released.await()
                    throw IllegalStateException("Factory finished after close")
                }
            },
        )
        try {
            session.open().assertSuccess()
            runCurrent()
            val unloading = async { session.unload() }
            runCurrent()
            released.complete(Unit)
            unloading.await().assertSuccess()
            assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
            assertNull(session.state.value.chat.data.error)
        } finally { released.complete(Unit); session.retire() }
    }

    @Test
    fun failedOrCancelledFactoryEndsStartupAndReleasesItsOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = DeviceTestOwners(dispatcher).deviceControl
        for (cancelled in listOf(false, true)) {
            val owner = CompletableDeferred<String>()
            val session = conversationSession(
                deviceControl = deviceControl,
                ioDispatcher = dispatcher,
                host = mockk<AgentHostGateway> {
                    coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                        owner.complete(thirdArg())
                        if (cancelled) throw CancellationException("factory cancelled")
                        Result.Failure("factory failed")
                    }
                },
            )
            try {
                session.open().assertSuccess()
                runCurrent()
                val failed = session.state.value.chat
                assertEquals(ChatPhase.Failed, chatPhaseOf(failed))
                assertEquals(UiText.Literal(if (cancelled) "factory cancelled" else "factory failed"), failed.data.error)
                assertEquals("invalid_owner", deviceControl.displayPolicy(owner.await()).assertFailure().code)
                session.retire().assertSuccess()
                session.send(ChatPrompt("prompt", emptyList())).assertFailure()
            } finally { session.retire() }
        }
    }
}
