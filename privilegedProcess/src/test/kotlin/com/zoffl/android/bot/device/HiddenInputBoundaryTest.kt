package com.zoffl.android.bot.device

import android.app.Application
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDeviceInputGateway
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenGestureCanceller
import com.zoffl.android.bot.gateway.device.HiddenOwnerDisplay
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.handler.device.HiddenInputHandler
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkClass
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = HiddenInputBoundaryTest.NativeApplication::class)
class HiddenInputBoundaryTest {
    @Before
    fun mockNativeInput() {
        val type = Class.forName("android.hardware.input.InputManagerGlobal")
        mockkStatic(type.kotlin)
        val getInstance = type.getMethod("getInstance")
        val manager = mockkClass(type.kotlin)
        every { getInstance.invoke(null) } returns manager
        every { manager["injectInputEvent"](any<InputEvent>(), any<Int>()) } answers {
            val event = firstArg<InputEvent>()
            val motion = event as MotionEvent
            val display = InputEvent::class.java.getMethod("getDisplayId").invoke(event) as Int
            app.cancelled.add(CancelledGesture(display, motion.action, motion.x, motion.y, motion.source))
            app.cancelFailure?.let { throw it }
            assertEquals(2, secondArg<Int>())
            true
        }
    }

    @After
    fun releaseNativeInputMocks() {
        unmockkStatic(Class.forName("android.hardware.input.InputManagerGlobal").kotlin)
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication
    private val defaultGeom = HiddenDisplayGeometry(0, 0, 100, 200)

    @Test
    fun coordinatesThatOverflowNativePrecisionAreRejected() = withInput { input ->
        for (coords in listOf(
            listOf(Float.POSITIVE_INFINITY, 5f, 5f, 5f),
            listOf(5f, Float.POSITIVE_INFINITY, 5f, 5f),
            listOf(5f, 5f, Float.POSITIVE_INFINITY, 5f),
            listOf(5f, 5f, 5f, Float.POSITIVE_INFINITY),
        )) {
            assertEquals(
                "invalid_arguments",
                input.swipe("owner", null, false, defaultGeom, coords[0], coords[1], coords[2], coords[3], 20).assertFailure().code,
            )
        }
    }

    @Test
    fun inputOutsideTheDisplayIsRejectedBeforeNativeExecution() = withInput { input ->
        for ([x, y] in listOf(-1f to 10f, 10f to -1f, 100f to 10f, 10f to 200f)) {
            assertEquals("invalid_arguments", input.swipe("owner", null, false, defaultGeom, x, y, x, y, 20).assertFailure().code)
        }
    }

    @Test
    fun aSwipeEndingOutsideTheDisplayIsRejectedBeforeNativeExecution() = withInput { input ->
        for ([x, y] in listOf(-1f to 10f, 10f to -1f, 100f to 10f, 10f to 200f)) {
            assertEquals("invalid_arguments", input.swipe("owner", null, false, defaultGeom, 5f, 5f, x, y, 20).assertFailure().code)
        }
    }

    @Test
    fun virtualDisplaysRejectActionsThatWouldControlThePhysicalDevice() = withInput { input ->
        val virtualGeom = HiddenDisplayGeometry(4, 0, 100, 200)
        assertEquals("unsupported_action", input.press("owner", null, true, virtualGeom, "home").assertFailure().code)
    }

    @Test
    fun unknownActionsAreRejected() = withInput { input ->
        assertEquals("invalid_arguments", input.press("owner", null, false, defaultGeom, "unknown").assertFailure().code)
    }

    @Test
    fun physicalNavigationUsesTheRequestedKeyAndDisplay() = withInput { input ->
        for ([action, key] in listOf("back" to "4", "home" to "3", "recents" to "187")) {
            input.press("owner", null, false, defaultGeom, action).assertSuccess()
            assertEquals(listOf("input", "-d", "0", "keyevent", key), app.commands.last())
        }
        assertEquals(3, app.commands.size)
        assertTrue(app.cancelled.isEmpty())
    }

    @Test
    fun physicalStatusBarActionsUseTheirNativeCommands() = withInput { input ->
        for ([action, command] in listOf("notifications" to "expand-notifications", "quick-settings" to "expand-settings")) {
            input.press("owner", null, false, defaultGeom, action).assertSuccess()
            assertEquals(listOf("cmd", "statusbar", command), app.commands.last())
        }
        assertEquals(2, app.commands.size)
        assertTrue(app.cancelled.isEmpty())
    }

    @Test
    fun nativeKeyAndStatusBarFailuresAreReturnedWithoutInjectingTouch() = withInput { input ->
        val failure = DeviceError("adb_failed", "The native command was rejected")
        app.commandResult = Result.Failure(failure)
        for (action in listOf("back", "notifications", "quick-settings")) {
            assertSame(failure, input.press("owner", null, false, defaultGeom, action).assertFailure())
        }
        assertEquals(3, app.commands.size)
        assertTrue(app.cancelled.isEmpty())
    }

    @Test
    fun aFailedSwipeCancelsUncertainNativeTouchOnTheSameDisplay() = withInput { input ->
        val failure = DeviceError("adb_failed", "Input timed out after injection")
        app.commandResult = Result.Failure(failure)
        assertSame(failure, input.swipe("owner", null, false, defaultGeom, 5f, 10f, 20f, 30f, 40).assertFailure())
        assertEquals(listOf(listOf("input", "-d", "0", "swipe", "5.0", "10.0", "20.0", "30.0", "40")), app.commands)
        assertEquals(listOf(CancelledGesture(0, MotionEvent.ACTION_CANCEL, 20f, 30f, InputDevice.SOURCE_TOUCHSCREEN)), app.cancelled)
    }

    @Test
    fun aCompletedSwipeDoesNotCancelItsFinishedTouch() = withInput { input ->
        input.swipe("owner", null, false, defaultGeom, 5f, 10f, 20f, 30f, 40).assertSuccess()
        assertEquals(listOf(listOf("input", "-d", "0", "swipe", "5.0", "10.0", "20.0", "30.0", "40")), app.commands)
        assertTrue(app.cancelled.isEmpty())
    }

    @Test
    fun failedGestureCleanupPreservesTheOriginalInputFailure() = withInput { input ->
        val failure = DeviceError("adb_failed", "Input timed out after injection")
        app.commandResult = Result.Failure(failure)
        app.cancelFailure = SecurityException("Touch cancellation was denied")
        assertSame(failure, input.swipe("owner", null, false, defaultGeom, 5f, 10f, 20f, 30f, 40).assertFailure())
        assertEquals(1, app.cancelled.size)
        assertEquals(1, app.commands.size)
    }

    @Test
    fun aCancelledSwipeStillCancelsUncertainNativeTouchAndRethrows() = withInput { input ->
        app.cancelCommand = true
        var cancelled = false
        try {
            input.swipe("owner", null, false, defaultGeom, 5f, 10f, 20f, 30f, 40)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(listOf(CancelledGesture(0, MotionEvent.ACTION_CANCEL, 20f, 30f, InputDevice.SOURCE_TOUCHSCREEN)), app.cancelled)
    }

    private fun withInput(block: suspend (HiddenInputHandler) -> Unit) = runTest {
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val displays = mockk<HiddenDisplaySession> {
            coEvery { resolveDisplayForInput(any(), any(), any(), any()) } answers {
                val geom = arg<HiddenDisplayGeometry?>(3) ?: defaultGeom
                Result.Success(HiddenOwnerDisplay(geom.displayId, geom.displayId != 0, geom))
            }
            coEvery { verifyDisplayOwnership(any(), any(), any()) } returns Result.Success(Unit)
        }
        val shell = mockk<HiddenShell> {
            coEvery { run(*anyVararg()) } answers { app.command(firstArg()) }
        }
        val gestureCanceller = HiddenGestureCanceller(dispatchers)
        block(HiddenInputHandler(displays, HiddenDeviceInputGateway(shell, gestureCanceller)))
    }

    data class CancelledGesture(val displayId: Int, val action: Int, val x: Float, val y: Float, val source: Int)

    class NativeApplication : Application() {
        val commands = mutableListOf<List<String>>()
        var commandResult: Result<String, DeviceError> = Result.Success("")
        var cancelCommand = false
        val cancelled = mutableListOf<CancelledGesture>()
        var cancelFailure: RuntimeException? = null

        fun command(arguments: Array<out String>): Result<String, DeviceError> {
            commands.add(arguments.toList())
            if (cancelCommand) throw CancellationException("Swipe cancelled")
            return commandResult
        }
    }
}
