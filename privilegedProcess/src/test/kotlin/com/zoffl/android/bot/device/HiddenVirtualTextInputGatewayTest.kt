package com.zoffl.android.bot.device

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.app.UiAutomation
import android.os.Bundle
import android.os.SystemClock
import android.util.SparseArray
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenVirtualTextInputGateway
import com.zoffl.android.bot.gateway.device.VirtualTextActionOutcome
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.unmockkConstructor
import java.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSystemClock

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34, 37], application = Application::class)
class HiddenVirtualTextInputGatewayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val connectMethod = UiAutomation::class.java.getMethod("connectWithTimeout", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
    private val destroyMethod = UiAutomation::class.java.getMethod("destroy")

    @After fun releaseMocks() = unmockkConstructor(UiAutomation::class)

    @Test
    fun performsAndRejectsPrimaryAccessibilityActionsAndDestroysClient() = runTest {
        val args = slot<Bundle>()
        val performed = mockEditableNode(setTextResult = true, imeEnterResult = true, argsSlot = args)
        val rejected = mockEditableNode(setTextResult = false, imeEnterResult = false)
        var current = performed
        val destroyed = mockUiAutomation(windowsProvider = { mapOf(7 to listOf(mockWindow(true, 1, current))) })
        val gateway = createGateway()

        assertEquals(VirtualTextActionOutcome.Performed, gateway.trySetText(7, deadline(), "Hello \u4f60\u597d").assertSuccess())
        assertEquals("Hello \u4f60\u597d", args.captured.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)?.toString())
        assertEquals(VirtualTextActionOutcome.Performed, gateway.tryEditorAction(7, deadline()).assertSuccess())

        current = rejected
        assertEquals(VirtualTextActionOutcome.Rejected, gateway.trySetText(7, deadline(), "Hi").assertSuccess())
        assertEquals(VirtualTextActionOutcome.Rejected, gateway.tryEditorAction(7, deadline()).assertSuccess())
        assertEquals(4, destroyed.size)
    }

    @Test
    fun prefersHigherLayerPopupWindowAndFallsBackToDepthFirstFocusSearch() = runTest {
        val popupArgs = slot<Bundle>()
        val popupEditor = mockEditableNode(argsSlot = popupArgs)
        val popupRoot = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { isFocused } returns false
            every { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } returns null
            every { childCount } returns 2
            every { getChild(0) } returns null
            every { getChild(1) } returns popupEditor
        }
        mockUiAutomation(
            windowsProvider = {
                mapOf(7 to listOf(mockWindow(true, 1, mockEditableNode()), mockWindow(true, 2, popupRoot)))
            },
        )

        assertEquals(VirtualTextActionOutcome.Performed, createGateway().trySetText(7, deadline(), "Popup").assertSuccess())
        assertEquals("Popup", popupArgs.captured.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)?.toString())
    }

    @Test
    fun pollsFocusHandlesNonEditableExpiredLeaseAndAutomationFailures() = runTest {
        val editor = mockEditableNode()
        val nonEditable = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { isFocused } returns true
            every { isEditable } returns false
            every { isEnabled } returns true
            every { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } returns this
        }
        var calls = 0
        var mode = "poll"
        var connectError: Throwable? = null
        mockUiAutomation(
            windowsProvider = {
                when (mode) {
                    "poll" -> if (++calls < 3) emptyMap() else mapOf(7 to listOf(mockWindow(true, 1, editor)))
                    else -> mapOf(7 to listOf(mockWindow(true, 1, nonEditable)))
                }
            },
            connectErrorProvider = { connectError },
        )
        val gateway = createGateway()

        assertEquals(VirtualTextActionOutcome.Performed, runWithClockAdvance { gateway.trySetText(7, deadline(), "ready") }.assertSuccess())

        mode = "nonEditable"
        assertEquals(VirtualTextActionOutcome.NotFound, runWithClockAdvance(12) { gateway.trySetText(7, deadline(), "hi") }.assertSuccess())
        assertEquals("cancelled", gateway.trySetText(7, SystemClock.uptimeMillis(), "hi").assertFailure().code)

        connectError = IllegalStateException("already registered")
        assertEquals("adb_failed", gateway.trySetText(7, deadline(), "fail").assertFailure().code)
        connectError = NoSuchMethodError("missing")
        assertEquals("adb_failed", gateway.trySetText(7, deadline(), "fail").assertFailure().code)

        ShadowDisplayManager.removeDisplay(Display.DEFAULT_DISPLAY)
        assertEquals("display_unavailable", gateway.trySetText(7, deadline(), "x").assertFailure().code)
    }

    private fun deadline(): Long = SystemClock.uptimeMillis() + 5_000

    private suspend fun TestScope.runWithClockAdvance(
        steps: Int = 4,
        block: suspend () -> Result<VirtualTextActionOutcome, DeviceError>,
    ): Result<VirtualTextActionOutcome, DeviceError> {
        var result: Result<VirtualTextActionOutcome, DeviceError>? = null
        val job = launch { result = block() }
        repeat(steps) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(50))
            advanceTimeBy(50)
            runCurrent()
        }
        job.join()
        return result!!
    }

    private fun TestScope.createGateway() = HiddenVirtualTextInputGateway(app, mockDispatchers(StandardTestDispatcher(testScheduler)))

    private fun mockUiAutomation(
        windowsProvider: () -> Map<Int, List<AccessibilityWindowInfo>>,
        connectErrorProvider: () -> Throwable? = { null },
    ): MutableList<Unit> {
        val destroyed = mutableListOf<Unit>()
        val info = AccessibilityServiceInfo()
        mockkConstructor(UiAutomation::class)
        every { connectMethod.invoke(anyConstructed<UiAutomation>(), any<Int>(), any<Long>()) } answers {
            connectErrorProvider()?.let { throw it }
            Unit
        }
        every { anyConstructed<UiAutomation>().serviceInfo } returns info
        every { anyConstructed<UiAutomation>().serviceInfo = any() } returns Unit
        every { anyConstructed<UiAutomation>().windowsOnAllDisplays } answers {
            SparseArray<List<AccessibilityWindowInfo>>().apply {
                for ([displayId, windows] in windowsProvider()) put(displayId, windows)
            }
        }
        every { destroyMethod.invoke(anyConstructed<UiAutomation>()) } answers { destroyed.add(Unit); Unit }
        return destroyed
    }

    private fun mockWindow(focused: Boolean, layer: Int, root: AccessibilityNodeInfo?): AccessibilityWindowInfo = mockk {
        every { isFocused } returns focused
        every { this@mockk.layer } returns layer
        every { this@mockk.root } returns root
    }

    private fun mockEditableNode(
        setTextResult: Boolean = true,
        imeEnterResult: Boolean = true,
        argsSlot: CapturingSlot<Bundle>? = null,
    ): AccessibilityNodeInfo = mockk(relaxed = true) {
        every { isFocused } returns true
        every { isEditable } returns true
        every { isEnabled } returns true
        every { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } returns this
        if (argsSlot != null) every { performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, capture(argsSlot)) } returns setTextResult
        else every { performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, any()) } returns setTextResult
        every { performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) } returns imeEnterResult
    }
}
