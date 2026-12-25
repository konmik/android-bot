package com.zoffl.android.bot.device

import android.app.Application
import android.os.Binder
import android.os.IBinder
import android.view.WindowManager
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.gateway.device.selectInputWindow

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34, 35])
class InputWindowSelectionTest {
    @Test
    fun noWindowsMeansNoApplicationCanReceiveInput() {
        assertNull(selectInputWindow(emptyArray<Any>(), 4, "example.app", 12345))
    }

    @Test
    fun applicationAndSubwindowTypesIncludeBothDocumentedBoundaries() {
        for (type in listOf(WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW, WindowManager.LayoutParams.LAST_APPLICATION_WINDOW,
            WindowManager.LayoutParams.FIRST_SUB_WINDOW, WindowManager.LayoutParams.LAST_SUB_WINDOW)) {
            val input = window(type = type)
            assertSame(input, selectInputWindow(arrayOf(input), 4, "example.app", 12345))
        }
    }

    @Test
    fun typesOutsideTheApplicationAndSubwindowRangesCannotReceiveInput() {
        for (type in listOf(WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW - 1, WindowManager.LayoutParams.LAST_APPLICATION_WINDOW + 1,
            WindowManager.LayoutParams.FIRST_SUB_WINDOW - 1, WindowManager.LayoutParams.LAST_SUB_WINDOW + 1)) {
            assertNull(selectInputWindow(arrayOf(window(type = type)), 4, "example.app", 12345))
        }
    }

    @Test
    fun windowsOnOtherDisplaysAndWindowsWithoutAnEligibleInputChannelAreSkipped() {
        val selected = window()
        val candidates = arrayOf(window(display = 0), window(config = config("NOT_VISIBLE")),
            window(config = config("NOT_FOCUSABLE")), window(config = config("NO_INPUT_CHANNEL"), token = null), selected)
        assertSame(selected, selectInputWindow(candidates, 4, "example.app", 12345))
    }

    @Test
    fun aFocusableWindowCanReceiveKeyboardInputWithoutReceivingTouch() {
        val selected = window(config = config("NOT_TOUCHABLE"))
        assertSame(selected, selectInputWindow(arrayOf(selected), 4, "example.app", 12345))
    }

    @Test
    fun aForeignOwnerOfTheFirstEligibleWindowBlocksInputToWindowsBehindIt() {
        for (foreign in listOf(window(uid = 12346), window(ownerPackage = "another.app"))) {
            assertNull(selectInputWindow(arrayOf(foreign, window()), 4, "example.app", 12345))
        }
    }

    @Test
    fun theFirstMatchingWindowOwnsInputEvenWhenAnotherMatchingWindowIsBehindIt() {
        val first = window()
        assertSame(first, selectInputWindow(arrayOf(first, window()), 4, "example.app", 12345))
    }

    private fun config(name: String): Int = Class.forName("android.os.InputConfig").getField(name).getInt(null)

    private fun window(display: Int = 4, config: Int = 0, type: Int = WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW,
        uid: Int = 12345, ownerPackage: String = "example.app", token: IBinder? = Binder()): Any {
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val applicationClass = Class.forName("android.view.InputApplicationHandle")
        return windowClass.getConstructor(applicationClass, Int::class.javaPrimitiveType).newInstance(null, display).also {
            windowClass.getField("inputConfig").setInt(it, config)
            windowClass.getField("layoutParamsType").setInt(it, type)
            windowClass.getField("ownerUid").setInt(it, uid)
            windowClass.getField("packageName").set(it, ownerPackage)
            windowClass.getField("token").set(it, token)
        }
    }
}
