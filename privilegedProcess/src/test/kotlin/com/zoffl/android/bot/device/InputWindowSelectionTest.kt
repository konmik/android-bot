package com.zoffl.android.bot.device

import android.app.Application
import android.view.WindowManager
import com.zoffl.android.bot.gateway.device.InputWindowCandidate
import com.zoffl.android.bot.gateway.device.selectTopmostInputWindowIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34, 35])
class InputWindowSelectionTest {
    @Test
    fun noWindowsMeansNoApplicationCanReceiveInput() {
        assertNull(selectTopmostInputWindowIndex(emptyList(), 4, "example.app", 12345))
    }

    @Test
    fun applicationAndSubwindowTypesIncludeBothDocumentedBoundaries() {
        for (type in listOf(
            WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW,
            WindowManager.LayoutParams.LAST_APPLICATION_WINDOW,
            WindowManager.LayoutParams.FIRST_SUB_WINDOW,
            WindowManager.LayoutParams.LAST_SUB_WINDOW,
        )) {
            assertEquals(0, selectTopmostInputWindowIndex(listOf(candidate(index = 0, type = type)), 4, "example.app", 12345))
        }
    }

    @Test
    fun typesOutsideTheApplicationAndSubwindowRangesCannotReceiveInput() {
        for (type in listOf(
            WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW - 1,
            WindowManager.LayoutParams.LAST_APPLICATION_WINDOW + 1,
            WindowManager.LayoutParams.FIRST_SUB_WINDOW - 1,
            WindowManager.LayoutParams.LAST_SUB_WINDOW + 1,
        )) {
            assertNull(selectTopmostInputWindowIndex(listOf(candidate(index = 0, type = type)), 4, "example.app", 12345))
        }
    }

    @Test
    fun windowsOnOtherDisplaysAndWindowsWithoutAnEligibleInputChannelAreSkipped() {
        val candidates = listOf(
            candidate(index = 0, display = 0),
            candidate(index = 1, visible = false),
            candidate(index = 2, focusable = false),
            candidate(index = 3, hasToken = false),
            candidate(index = 4),
        )
        assertEquals(4, selectTopmostInputWindowIndex(candidates, 4, "example.app", 12345))
    }

    @Test
    fun aFocusableWindowCanReceiveKeyboardInputWithoutReceivingTouch() {
        assertEquals(0, selectTopmostInputWindowIndex(listOf(candidate(index = 0)), 4, "example.app", 12345))
    }

    @Test
    fun aForeignOwnerOfTheFirstEligibleWindowBlocksInputToWindowsBehindIt() {
        for (foreign in listOf(candidate(index = 0, uid = 12346), candidate(index = 0, ownerPackage = "another.app"))) {
            assertNull(selectTopmostInputWindowIndex(listOf(foreign, candidate(index = 1)), 4, "example.app", 12345))
        }
    }

    @Test
    fun theFirstMatchingWindowOwnsInputEvenWhenAnotherMatchingWindowIsBehindIt() {
        assertEquals(0, selectTopmostInputWindowIndex(listOf(candidate(index = 0), candidate(index = 1)), 4, "example.app", 12345))
    }

    private fun candidate(
        index: Int,
        display: Int = 4,
        visible: Boolean = true,
        focusable: Boolean = true,
        type: Int = WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW,
        hasToken: Boolean = true,
        uid: Int = 12345,
        ownerPackage: String? = "example.app",
    ) = InputWindowCandidate(index, display, visible, focusable, type, hasToken, uid, ownerPackage)
}
