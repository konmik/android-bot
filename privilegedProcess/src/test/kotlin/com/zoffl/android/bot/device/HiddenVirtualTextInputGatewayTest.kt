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
import org.junit.Assert.assertTrue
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
    private val connectMethod = UiAutomation::class.java.getMethod(
        "connectWithTimeout",
        Int::class.javaPrimitiveType,
        Long::class.javaPrimitiveType,
    )
    private val destroyMethod = UiAutomation::class.java.getMethod("destroy")

    @After
    fun releaseMocks() {
        unmockkConstructor(UiAutomation::class)
    }

    @Test
    fun trySetTextAndEditorActionUsePrimaryAccessibilityActions() = runTest {
        val setTextArgs = slot<Bundle>()
        val editor = mockEditableNode(focused = true, setTextResult = true, imeEnterResult = true, argsSlot = setTextArgs)
        val window = mockWindow(focused = true, layer = 1, root = editor)
        val destroyed = mockUiAutomation(windowsByDisplay = mapOf(7 to listOf(window)))
        val gateway = createGateway()

        assertEquals(
            VirtualTextActionOutcome.Performed,
            gateway.trySetText(7, SystemClock.uptimeMillis() + 5_000, "Hello \u4f60\u597d").assertSuccess(),
        )
        assertEquals(
            "Hello \u4f60\u597d",
            setTextArgs.captured.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)?.toString(),
        )
        assertEquals(
            VirtualTextActionOutcome.Performed,
            gateway.tryEditorAction(7, SystemClock.uptimeMillis() + 5_000).assertSuccess(),
        )
        assertEquals(2, destroyed.size)
    }

    @Test
    fun prefersHigherLayerFocusedPopupWindowAndFallsBackToDepthFirstSearch() = runTest {
        val backgroundArgs = slot<Bundle>()
        val popupArgs = slot<Bundle>()
        val backgroundEditor = mockEditableNode(focused = true, setTextResult = true, argsSlot = backgroundArgs)
        val popupEditor = mockEditableNode(focused = true, setTextResult = true, argsSlot = popupArgs)
        val popupRoot = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { isFocused } returns false
            every { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } returns null
            every { childCount } returns 2
            every { getChild(0) } returns null
            every { getChild(1) } returns popupEditor
        }
        val windows = listOf(
            mockWindow(focused = true, layer = 1, root = backgroundEditor),
            mockWindow(focused = true, layer = 2, root = popupRoot),
        )
        mockUiAutomation(windowsByDisplay = mapOf(7 to windows))
        val gateway = createGateway()

        assertEquals(
            VirtualTextActionOutcome.Performed,
            gateway.trySetText(7, SystemClock.uptimeMillis() + 5_000, "Popup text").assertSuccess(),
        )
        assertTrue(popupArgs.isCaptured)
        assertEquals(
            "Popup text",
            popupArgs.captured.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)?.toString(),
        )
    }

    @Test
    fun returnsRejectedWhenFocusedEditableNodeRejectsSetTextOrImeEnter() = runTest {
        val editor = mockEditableNode(focused = true, setTextResult = false, imeEnterResult = false)
        mockUiAutomation(windowsByDisplay = mapOf(7 to listOf(mockWindow(focused = true, layer = 1, root = editor))))
        val gateway = createGateway()

        assertEquals(
            VirtualTextActionOutcome.Rejected,
            gateway.trySetText(7, SystemClock.uptimeMillis() + 5_000, "Hi").assertSuccess(),
        )
        assertEquals(
            VirtualTextActionOutcome.Rejected,
            gateway.tryEditorAction(7, SystemClock.uptimeMillis() + 5_000).assertSuccess(),
        )
    }

    @Test
    fun returnsNotFoundForNonEditableOrMissingFocusAndCancelledForExpiredLease() = runTest {
        val nonEditable = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { isFocused } returns true
            every { isEditable } returns false
            every { isEnabled } returns true
            every { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } returns this
        }
        mockUiAutomation(windowsByDisplay = mapOf(7 to listOf(mockWindow(focused = true, layer = 1, root = nonEditable))))
        val gateway = createGateway()

        val expired = gateway.trySetText(7, SystemClock.uptimeMillis(), "hi").assertFailure()
        assertEquals("cancelled", expired.code)

        var notFound: Result<VirtualTextActionOutcome, DeviceError>? = null
        val job = launch { notFound = gateway.trySetText(7, SystemClock.uptimeMillis() + 5_000, "hi") }
        repeat(12) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(50))
            advanceTimeBy(50)
            runCurrent()
        }
        job.join()
        assertEquals(VirtualTextActionOutcome.NotFound, notFound!!.assertSuccess())
    }

    @Test
    fun pollsUntilEditableFocusAppearsAndHandlesAutomationFailures() = runTest {
        val editor = mockEditableNode(focused = true, setTextResult = true)
        var calls = 0
        var connectFailure: Throwable? = null
        mockUiAutomation(
            windowsProvider = {
                calls += 1
                if (calls < 3) emptyMap() else mapOf(7 to listOf(mockWindow(focused = true, layer = 1, root = editor)))
            },
            connectErrorProvider = { connectFailure },
        )
        val gateway = createGateway()

        var result: Result<VirtualTextActionOutcome, DeviceError>? = null
        val job = launch { result = gateway.trySetText(7, SystemClock.uptimeMillis() + 5_000, "ready") }
        repeat(4) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(50))
            advanceTimeBy(50)
            runCurrent()
        }
        job.join()
        assertEquals(VirtualTextActionOutcome.Performed, result!!.assertSuccess())

        connectFailure = IllegalStateException("already registered")
        assertEquals("adb_failed", gateway.trySetText(7, SystemClock.uptimeMillis() + 5_000, "fail").assertFailure().code)

        connectFailure = NoSuchMethodError("missing")
        assertEquals("adb_failed", gateway.trySetText(7, SystemClock.uptimeMillis() + 5_000, "fail").assertFailure().code)

        ShadowDisplayManager.removeDisplay(Display.DEFAULT_DISPLAY)
        assertEquals("display_unavailable", gateway.trySetText(7, SystemClock.uptimeMillis() + 5_000, "x").assertFailure().code)
    }

    private fun TestScope.createGateway(): HiddenVirtualTextInputGateway =
        HiddenVirtualTextInputGateway(app, mockDispatchers(StandardTestDispatcher(testScheduler)))

    private fun mockUiAutomation(
        windowsByDisplay: Map<Int, List<AccessibilityWindowInfo>> = emptyMap(),
        windowsProvider: (() -> Map<Int, List<AccessibilityWindowInfo>>)? = null,
        connectErrorProvider: (() -> Throwable?)? = null,
    ): MutableList<Unit> {
        val destroyed = mutableListOf<Unit>()
        val info = AccessibilityServiceInfo()
        mockkConstructor(UiAutomation::class)
        every { connectMethod.invoke(anyConstructed<UiAutomation>(), any<Int>(), any<Long>()) } answers {
            connectErrorProvider?.invoke()?.let { throw it }
            Unit
        }
        every { anyConstructed<UiAutomation>().serviceInfo } returns info
        every { anyConstructed<UiAutomation>().serviceInfo = any() } returns Unit
        every { anyConstructed<UiAutomation>().windowsOnAllDisplays } answers {
            val map = windowsProvider?.invoke() ?: windowsByDisplay
            SparseArray<List<AccessibilityWindowInfo>>().apply {
                for ([displayId, windows] in map) put(displayId, windows)
            }
        }
        every { destroyMethod.invoke(anyConstructed<UiAutomation>()) } answers {
            destroyed.add(Unit)
            Unit
        }
        return destroyed
    }

    private fun mockWindow(
        focused: Boolean,
        layer: Int,
        root: AccessibilityNodeInfo?,
    ): AccessibilityWindowInfo = mockk {
        every { isFocused } returns focused
        every { this@mockk.layer } returns layer
        every { this@mockk.root } returns root
    }

    private fun mockEditableNode(
        focused: Boolean,
        setTextResult: Boolean = true,
        imeEnterResult: Boolean = true,
        argsSlot: CapturingSlot<Bundle>? = null,
    ): AccessibilityNodeInfo = mockk(relaxed = true) {
        every { isFocused } returns focused
        every { isEditable } returns true
        every { isEnabled } returns true
        every { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } returns if (focused) this else null
        if (argsSlot != null) {
            every { performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, capture(argsSlot)) } returns setTextResult
        } else {
            every { performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, any()) } returns setTextResult
        }
        every { performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) } returns imeEnterResult
    }
}
