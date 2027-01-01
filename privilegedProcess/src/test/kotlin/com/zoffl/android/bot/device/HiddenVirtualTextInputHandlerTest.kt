package com.zoffl.android.bot.device

import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenInputLease
import com.zoffl.android.bot.gateway.device.HiddenInputMethodGateway
import com.zoffl.android.bot.gateway.device.HiddenInputProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenOwnerDisplay
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.HiddenVirtualDisplayGateway
import com.zoffl.android.bot.gateway.device.HiddenVirtualTextInputGateway
import com.zoffl.android.bot.gateway.device.VirtualKeyStep
import com.zoffl.android.bot.gateway.device.VirtualTextActionOutcome
import com.zoffl.android.bot.handler.device.HiddenTextInputHandler
import com.zoffl.android.bot.handler.device.buildVirtualTextReplacementSteps
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.stateful.device.HiddenDisplaySessionState
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34, 35])
class HiddenVirtualTextInputHandlerTest {
    private val display = HiddenOwnerDisplay(7, true, HiddenDisplayGeometry(7, 0, 640, 480))

    private class Harness(
        val displays: HiddenDisplaySession,
        val displayState: MutableStateFlow<HiddenDisplaySessionState>,
        val takeovers: MutableSharedFlow<HiddenTakeoverEvent>,
        val displayGateway: HiddenVirtualDisplayGateway,
        val inputMethod: HiddenInputMethodGateway,
        val inputProvider: HiddenInputProviderGateway,
        val virtualInput: HiddenVirtualTextInputGateway,
        val handler: HiddenTextInputHandler,
    )

    @After
    fun releaseMocks() {
        unmockkStatic(KeyCharacterMap::class)
    }

    @Test
    fun runsVirtualTextAndEditorActionWithOwnershipChecksWithoutTouchingIme() = runTest {
        val harness = createHarness()

        typeText(harness.handler).assertSuccess()
        performEditorAction(harness.handler).assertSuccess()

        coVerifyOrder {
            harness.displays.verifyDisplayOwnership("owner", null, true)
            harness.virtualInput.trySetText(7, any(), "hi")
            harness.displays.verifyDisplayOwnership("owner", null, true)
            harness.displays.verifyDisplayOwnership("owner", null, true)
            harness.virtualInput.tryEditorAction(7, any())
            harness.displays.verifyDisplayOwnership("owner", null, true)
        }
        coVerify(exactly = 0) { harness.displayGateway.sendVirtualKeyEvents(any(), any()) }
        coVerify(exactly = 0) { harness.inputMethod.readSettings(any()) }
        coVerify(exactly = 0) { harness.inputMethod.activate(any(), any()) }
        coVerify(exactly = 0) { harness.inputProvider.querySession(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun fallsBackToVirtualKeyboardWhenAccessibilityActionIsRejectedAndMapsNotFound() = runTest {
        val harness = createHarness()
        val sentSteps = mutableListOf<List<VirtualKeyStep>>()
        coEvery { harness.virtualInput.trySetText(7, any(), any()) } returns Result.Success(VirtualTextActionOutcome.Rejected)
        coEvery { harness.virtualInput.tryEditorAction(7, any()) } returns Result.Success(VirtualTextActionOutcome.Rejected)
        coEvery { harness.displayGateway.sendVirtualKeyEvents(7, any()) } answers {
            sentSteps.add(secondArg())
            Result.Success(Unit)
        }

        typeText(harness.handler, "Hi").assertSuccess()
        typeText(harness.handler, "").assertSuccess()
        performEditorAction(harness.handler).assertSuccess()

        assertEquals(3, sentSteps.size)
        assertEquals(
            listOf(
                VirtualKeyStep(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_DOWN),
                VirtualKeyStep(KeyEvent.KEYCODE_A, KeyEvent.ACTION_DOWN),
                VirtualKeyStep(KeyEvent.KEYCODE_A, KeyEvent.ACTION_UP),
                VirtualKeyStep(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_UP),
                VirtualKeyStep(KeyEvent.KEYCODE_DEL, KeyEvent.ACTION_DOWN),
                VirtualKeyStep(KeyEvent.KEYCODE_DEL, KeyEvent.ACTION_UP),
            ),
            sentSteps[0].take(6),
        )
        assertTrue(sentSteps[0].size > 6)
        assertEquals(6, sentSteps[1].size)
        assertEquals(
            listOf(
                VirtualKeyStep(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN),
                VirtualKeyStep(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP),
            ),
            sentSteps[2],
        )

        assertEquals("action_failed", typeText(harness.handler, "\u4f60\u597d").assertFailure().code)
        val keyMap = mockk<KeyCharacterMap> {
            every { getEvents(any()) } returns arrayOf(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_UNKNOWN, 0))
        }
        mockkStatic(KeyCharacterMap::class)
        every { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) } returns keyMap
        assertEquals("action_failed", buildVirtualTextReplacementSteps("a").assertFailure().code)
        every { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) } throws IllegalStateException("keymap missing")
        assertEquals("action_failed", buildVirtualTextReplacementSteps("a").assertFailure().code)

        coEvery { harness.virtualInput.trySetText(7, any(), any()) } returns Result.Success(VirtualTextActionOutcome.NotFound)
        coEvery { harness.virtualInput.tryEditorAction(7, any()) } returns Result.Success(VirtualTextActionOutcome.NotFound)
        assertEquals("not_found", typeText(harness.handler).assertFailure().code)
        assertEquals("not_found", performEditorAction(harness.handler).assertFailure().code)
    }

    @Test
    fun cancelsVirtualInputImmediatelyWhenMatchingTakeoverOrSessionCloseArrives() = runTest {
        val harness = createHarness()
        val started = Channel<Unit>(1)
        var inputCancelled = false
        coEvery { harness.virtualInput.trySetText(7, any(), "hi") } coAnswers {
            started.trySend(Unit)
            try {
                delay(10_000)
                Result.Success(VirtualTextActionOutcome.Performed)
            } finally {
                inputCancelled = true
            }
        }

        var outcome: Result<Unit, DeviceError>? = null
        val job = launch { outcome = typeText(harness.handler, expectedGeneration = 1L) }
        started.receive()

        harness.takeovers.emit(HiddenTakeoverEvent("other-owner", 1L))
        harness.takeovers.emit(HiddenTakeoverEvent("owner", 99L))
        runCurrent()
        assertFalse(inputCancelled)

        harness.takeovers.emit(HiddenTakeoverEvent("owner", 1L))
        job.join()

        assertTrue(inputCancelled)
        assertEquals("user_takeover", outcome!!.assertFailure().code)

        inputCancelled = false
        val closeJob = launch { outcome = typeText(harness.handler, expectedGeneration = 1L) }
        started.receive()
        harness.displayState.value = harness.displayState.value.copy(closed = true)
        closeJob.join()
        assertTrue(inputCancelled)
        assertEquals("hidden_target_required", outcome.assertFailure().code)

        for (mutated in listOf(
            HiddenDisplaySessionState(owner = "other", generation = 1L, displayId = 7),
            HiddenDisplaySessionState(owner = "owner", generation = 1L, displayId = 8),
            HiddenDisplaySessionState(owner = "owner", generation = 2L, displayId = 7),
        )) {
            harness.displayState.value = HiddenDisplaySessionState(owner = "owner", generation = 1L, displayId = 7)
            inputCancelled = false
            var lostOutcome: Result<Unit, DeviceError>? = null
            val lostJob = launch { lostOutcome = typeText(harness.handler, expectedGeneration = 1L) }
            started.receive()
            harness.displayState.value = mutated
            lostJob.join()
            assertTrue(inputCancelled)
            assertEquals("hidden_target_required", lostOutcome!!.assertFailure().code)
        }
    }

    @Test
    fun handlesOwnershipFailuresVirtualInputFailureAndOuterCancellation() = runTest {
        val harness = createHarness()
        coEvery { harness.displays.verifyDisplayOwnership("owner", null, true) } returns
            Result.Failure(DeviceError("user_takeover", "before input"))
        assertEquals("user_takeover", typeText(harness.handler).assertFailure().code)
        coVerify(exactly = 0) { harness.virtualInput.trySetText(any(), any(), any()) }

        coEvery { harness.displays.verifyDisplayOwnership("owner", null, true) } returns Result.Success(Unit)
        coEvery { harness.virtualInput.trySetText(7, any(), "hi") } returns
            Result.Failure(DeviceError("adb_failed", "automation failed"))
        assertEquals("adb_failed", typeText(harness.handler).assertFailure().code)

        coEvery { harness.virtualInput.trySetText(7, any(), "hi") } returns Result.Success(VirtualTextActionOutcome.Performed)
        coEvery { harness.displays.verifyDisplayOwnership("owner", null, true) } returnsMany listOf(
            Result.Success(Unit),
            Result.Failure(DeviceError("user_takeover", "after input")),
        )
        assertEquals("user_takeover", typeText(harness.handler).assertFailure().code)

        coEvery { harness.displays.verifyDisplayOwnership("owner", null, true) } returns Result.Success(Unit)
        val started = Channel<Unit>(1)
        coEvery { harness.virtualInput.trySetText(7, any(), "hi") } coAnswers {
            started.trySend(Unit)
            delay(10_000)
            Result.Success(VirtualTextActionOutcome.Performed)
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

    private suspend fun typeText(
        handler: HiddenTextInputHandler,
        text: String = "hi",
        expectedGeneration: Long? = null,
    ): Result<Unit, DeviceError> =
        handler.typeText(
            "owner",
            expectedGeneration,
            true,
            null,
            HiddenInputLease("owner", "lease", SystemClock.uptimeMillis() + 10000),
            text,
            "com.example",
        )

    private suspend fun performEditorAction(handler: HiddenTextInputHandler): Result<Unit, DeviceError> =
        handler.performEditorAction(
            "owner",
            null,
            true,
            null,
            HiddenInputLease("owner", "lease", SystemClock.uptimeMillis() + 10000),
            "com.example",
        )

    private fun createHarness(): Harness {
        val tasks = mockk<HiddenTasks>(relaxed = true)
        val displayState = MutableStateFlow(HiddenDisplaySessionState(owner = "owner", generation = 1L, displayId = 7))
        val takeovers = MutableSharedFlow<HiddenTakeoverEvent>(extraBufferCapacity = 4)
        val displays = mockk<HiddenDisplaySession> {
            every { state } returns displayState
            every { this@mockk.takeovers } returns takeovers
            coEvery { resolveDisplayForInput(any(), any(), any(), any()) } returns Result.Success(display)
            coEvery { verifyDisplayOwnership("owner", any(), true) } returns Result.Success(Unit)
        }
        val displayGateway = mockk<HiddenVirtualDisplayGateway>(relaxed = true)
        val inputMethod = mockk<HiddenInputMethodGateway>(relaxed = true)
        val inputProvider = mockk<HiddenInputProviderGateway>(relaxed = true)
        val virtualInput = mockk<HiddenVirtualTextInputGateway> {
            coEvery { trySetText(7, any(), any()) } returns Result.Success(VirtualTextActionOutcome.Performed)
            coEvery { tryEditorAction(7, any()) } returns Result.Success(VirtualTextActionOutcome.Performed)
        }
        val handler = HiddenTextInputHandler(tasks, displays, displayGateway, inputMethod, inputProvider, virtualInput)
        return Harness(displays, displayState, takeovers, displayGateway, inputMethod, inputProvider, virtualInput, handler)
    }
}
