package com.zoffl.mybot.chat

import io.mockk.every

import kotlinx.serialization.json.jsonObject

import kotlinx.serialization.json.JsonObject

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.appJson

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.fixtures.conversationSession

import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import io.mockk.coEvery
import io.mockk.mockk
import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.util.Result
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
    private val reservations = mockk<AgentHostGateway> { coEvery { protectStorage(any()) } returns Result.Success("storage"); every { releaseStorage(any()) } returns Unit; every { prepareBackup() } returns Result.Success(Unit) }
    @Test
    fun aFactoryExceptionFailsStartupAndReleasesItsDeviceOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = DeviceTestOwners(dispatcher).deviceControl
        for (message in listOf("Workspace unavailable", null)) {
            var owner = ""
            val session = conversationSession(deviceControl = deviceControl,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
val registered = arg<String>(2)
owner = registered
                throw IllegalStateException(message)

            }
        })
            try {
                runCurrent()
                assertEquals(ChatPhase.Failed, session.state.value.chat.phase)
                assertEquals(message ?: "Could not start the session.", session.state.value.chat.error)
                assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
                assertFalse(session.send("Rejected after startup failed"))
            } finally { session.close() }
        }
    }

    @Test
    fun aFactoryFailureAfterCloseCannotPublishAnError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = DeviceTestOwners(dispatcher).deviceControl
        val released = CompletableDeferred<Unit>()
        var owner = ""
        val session = conversationSession(deviceControl = deviceControl,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
val registered = arg<String>(2)
owner = registered
            released.await()
            throw IllegalStateException("Factory finished after close")

            }
        })
        try {
            runCurrent()
            session.close()
            runCurrent()
            val closed = session.state.value
            released.complete(Unit)
            runCurrent()
            assertEquals(closed, session.state.value)
            assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
            session.awaitClosed("closed-factory").assertSuccess()
        } finally { released.complete(Unit); session.close() }
    }

    @Test
    fun failedOrCancelledFactoryEndsStartupAndReleasesItsOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = DeviceTestOwners(dispatcher).deviceControl
        for (cancelled in listOf(false, true)) {
            val owner = CompletableDeferred<String>()
            val session = conversationSession(deviceControl = deviceControl,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
val registered = arg<String>(2)
owner.complete(registered)
                if (cancelled) throw CancellationException("factory cancelled")
                Result.Failure("factory failed")

            }
        })
            try {
                runCurrent()
                val failed = session.state.value.chat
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
