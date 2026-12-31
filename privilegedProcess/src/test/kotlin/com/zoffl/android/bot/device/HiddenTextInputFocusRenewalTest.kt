package com.zoffl.android.bot.device

import android.content.ComponentName
import android.os.SystemClock
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenInputFocus
import com.zoffl.android.bot.gateway.device.HiddenInputLease
import com.zoffl.android.bot.gateway.device.HiddenInputMethodGateway
import com.zoffl.android.bot.gateway.device.HiddenInputProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenOwnerDisplay
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.InputSubmitResult
import com.zoffl.android.bot.gateway.device.RunningTaskSummary
import com.zoffl.android.bot.handler.device.HiddenTextInputHandler
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class HiddenTextInputFocusRenewalTest {
    private val display = HiddenOwnerDisplay(7, true, HiddenDisplayGeometry(7, 0, 640, 480))
    private val task = RunningTaskSummary(1, 7, ComponentName("com.example.target", "Editor"))

    private class Harness(
        val displays: HiddenDisplaySession,
        val takeovers: MutableSharedFlow<HiddenTakeoverEvent>,
        val inputProvider: HiddenInputProviderGateway,
        val focus: HiddenInputFocus,
        val handler: HiddenTextInputHandler,
    )

    @Test
    fun renewsFocusWithOwnershipChecksBeforeAndAfter() = runTest {
        val harness = createHarness()
        coEvery {
            harness.inputProvider.querySession("com.example", 7, "com.example.target", "owner", "lease", null)
        } returnsMany listOf(
            Result.Success(null),
            Result.Success(2L),
        )
        coEvery {
            harness.inputProvider.typeText("com.example", 7, "com.example.target", "owner", "lease", null, 2L, "hi")
        } returns Result.Success(InputSubmitResult.Performed)

        typeText(harness.handler).assertSuccess()

        coVerifyOrder {
            harness.displays.verifyDisplayOwnership("owner", null, true)
            harness.displays.verifyDisplayOwnership("owner", null, true)
            harness.focus.renewDisplayFocus(7, "com.example.target")
            harness.displays.verifyDisplayOwnership("owner", null, true)
            harness.inputProvider.typeText("com.example", 7, "com.example.target", "owner", "lease", null, 2L, "hi")
            harness.displays.verifyDisplayOwnership("owner", null, true)
        }
    }

    @Test
    fun cancelsFocusRenewalImmediatelyWhenTakeoverArrivesForOwner() = runTest {
        val harness = createHarness()
        coEvery {
            harness.inputProvider.querySession("com.example", 7, "com.example.target", "owner", "lease", null)
        } returns Result.Success(null)
        val started = Channel<Unit>(1)
        var focusCancelled = false
        coEvery { harness.focus.renewDisplayFocus(7, "com.example.target") } coAnswers {
            started.trySend(Unit)
            try {
                delay(10_000)
                Result.Success(Unit)
            } finally {
                focusCancelled = true
            }
        }

        var outcome: Result<Unit, DeviceError>? = null
        val job = launch { outcome = typeText(harness.handler) }
        started.receive()

        harness.takeovers.emit(HiddenTakeoverEvent("other-owner", 1L))
        runCurrent()
        assertFalse(focusCancelled)

        harness.takeovers.emit(HiddenTakeoverEvent("owner", 1L))
        job.join()

        assertTrue(focusCancelled)
        assertEquals("user_takeover", outcome!!.assertFailure().code)
        coVerify(exactly = 0) { harness.inputProvider.typeText(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun handlesOwnershipFailuresFocusFailureAndOuterCancellation() = runTest {
        val harness = createHarness()
        coEvery {
            harness.inputProvider.querySession("com.example", 7, "com.example.target", "owner", "lease", null)
        } returns Result.Failure(DeviceError("input_pending", "pending"))
        coEvery { harness.displays.verifyDisplayOwnership("owner", null, true) } returnsMany listOf(
            Result.Success(Unit),
            Result.Failure(DeviceError("user_takeover", "before focus")),
        )
        assertEquals("user_takeover", typeText(harness.handler).assertFailure().code)
        coVerify(exactly = 0) { harness.focus.renewDisplayFocus(any(), any()) }

        coEvery { harness.displays.verifyDisplayOwnership("owner", null, true) } returns Result.Success(Unit)
        coEvery { harness.focus.renewDisplayFocus(7, "com.example.target") } returns
            Result.Failure(DeviceError("focus_unavailable", "boom"))
        assertEquals("focus_unavailable", typeText(harness.handler).assertFailure().code)

        coEvery { harness.focus.renewDisplayFocus(7, "com.example.target") } returns Result.Success(Unit)
        coEvery { harness.displays.verifyDisplayOwnership("owner", null, true) } returnsMany listOf(
            Result.Success(Unit),
            Result.Success(Unit),
            Result.Failure(DeviceError("user_takeover", "after focus")),
        )
        assertEquals("user_takeover", typeText(harness.handler).assertFailure().code)

        coEvery { harness.displays.verifyDisplayOwnership("owner", null, true) } returns Result.Success(Unit)
        val started = Channel<Unit>(1)
        coEvery { harness.focus.renewDisplayFocus(7, "com.example.target") } coAnswers {
            started.trySend(Unit)
            delay(10_000)
            Result.Success(Unit)
        }
        var cancelled = false
        val job = launch {
            try {
                typeText(harness.handler)
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        started.receive()
        job.cancel()
        job.join()
        assertTrue(cancelled)
    }

    private suspend fun typeText(handler: HiddenTextInputHandler): Result<Unit, DeviceError> =
        handler.typeText(
            "owner",
            null,
            true,
            null,
            HiddenInputLease("owner", "lease", SystemClock.uptimeMillis() + 10000),
            "hi",
            "com.example",
        )

    private fun createHarness(): Harness {
        val tasks = mockk<HiddenTasks> {
            coEvery { listRunningTasks() } returns Result.Success(listOf(task))
        }
        val takeovers = MutableSharedFlow<HiddenTakeoverEvent>(extraBufferCapacity = 4)
        val displays = mockk<HiddenDisplaySession> {
            every { this@mockk.takeovers } returns takeovers
            coEvery { resolveDisplayForInput(any(), any(), any(), any()) } returns Result.Success(display)
            coEvery { verifyDisplayOwnership("owner", null, true) } returns Result.Success(Unit)
        }
        val inputMethod = mockk<HiddenInputMethodGateway>()
        val inputProvider = mockk<HiddenInputProviderGateway>()
        val focus = mockk<HiddenInputFocus> {
            coEvery { renewDisplayFocus(7, "com.example.target") } returns Result.Success(Unit)
        }
        val handler = HiddenTextInputHandler(tasks, displays, inputMethod, inputProvider, focus)
        return Harness(displays, takeovers, inputProvider, focus, handler)
    }
}
