package com.zoffl.mybot.device

import org.junit.After
import org.junit.Before
import io.mockk.mockkClass
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.mockk
import io.mockk.every
import android.app.ActivityManager
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.InputEvent
import android.view.InputDevice
import android.view.MotionEvent
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.HiddenDisplayController
import com.zoffl.mybot.gateway.device.HiddenInputController
import com.zoffl.mybot.gateway.device.HiddenTasks

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = HiddenInputBoundaryTest.NativeApplication::class)
class HiddenInputBoundaryTest {
    @Before
    fun mockNativeInput() {
        mockNativeStatic("android.app.ActivityTaskManager", "getService") { app.service }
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
        unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
        unmockkStatic(Class.forName("android.hardware.input.InputManagerGlobal").kotlin)
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication

    @Test
    fun returnsTheFocusedNativeTask() = withInput { input ->
        app.focused = root(7, 4)
        assertSame(app.focused, input.focusedRoot().assertSuccess())
    }

    @Test
    fun returnsNativeFocusQueryFailures() = withInput { input ->
        app.focusFailure = SecurityException("Native focus query was denied")
        assertEquals("focus_unavailable", input.focusedRoot().assertFailure().code)
    }

    @Test
    fun missingRecoveryDoesNotChangeFocus() = withInput { input ->
        app.focusFailure = SecurityException("No native query is needed")
        input.restoreFocus(Bundle()).assertSuccess()
        assertTrue(app.restored.isEmpty())
    }

    @Test
    fun restoresThePreviousTaskWhenTheControlledTaskStillHasFocus() = withInput { input ->
        app.focused = root(41, 4)
        app.currentTasks = listOf(task(41, 4))
        input.restoreFocus(recovery()).assertSuccess()
        assertEquals(listOf(7), app.restored)
    }

    @Test
    fun doesNotStealFocusAfterTheUserMovesToAnotherDisplay() = withInput { input ->
        app.focused = root(9, 0)
        app.currentTasks = listOf(task(41, 4))
        input.restoreFocus(recovery()).assertSuccess()
        assertTrue(app.restored.isEmpty())
    }

    @Test
    fun doesNotStealFocusFromAnotherTaskOnTheControlledDisplay() = withInput { input ->
        app.focused = root(9, 4)
        app.currentTasks = listOf(task(9, 4), task(41, 4))
        input.restoreFocus(recovery()).assertSuccess()
        assertTrue(app.restored.isEmpty())
    }

    @Test
    fun ignoresTasksOnOtherDisplaysWhenRestoringTheControlledTask() = withInput { input ->
        app.focused = root(41, 4)
        app.currentTasks = listOf(task(9, 0), task(41, 4))
        input.restoreFocus(recovery()).assertSuccess()
        assertEquals(listOf(7), app.restored)
    }

    @Test
    fun aClosedControlledTaskDoesNotChangeFocus() = withInput { input ->
        app.focused = root(41, 4)
        input.restoreFocus(recovery()).assertSuccess()
        assertTrue(app.restored.isEmpty())
    }

    @Test
    fun missingNativeFocusDoesNotRestoreAnUnverifiedTask() = withInput { input ->
        app.focused = null
        app.currentTasks = listOf(task(41, 4))
        input.restoreFocus(recovery()).assertSuccess()
        assertTrue(app.restored.isEmpty())
    }

    @Test
    fun aNativeRestoreFailureIsReportedToTheCaller() = withInput { input ->
        app.focused = root(41, 4)
        app.currentTasks = listOf(task(41, 4))
        app.restoreFailure = SecurityException("Native restore was denied")
        assertEquals("focus_unavailable", input.restoreFocus(recovery()).assertFailure().code)
    }

    @Test
    fun nativeTaskQueryFailurePreventsRestoringAnUnverifiedTask() = withInput { input ->
        app.focused = root(41, 4)
        app.taskFailure = SecurityException("Native task query was denied")
        assertEquals("adb_failed", input.restoreFocus(recovery()).assertFailure().code)
        assertTrue(app.restored.isEmpty())
    }

    @Test
    fun unrelatedActionsDoNotQueryOrChangeFocus() = withInput { input ->
        app.focusFailure = SecurityException("No native query is needed")
        val expected = JSONObject().put("captured", true)
        assertSame(expected, input.preservingFocus(JSONObject().put("operation", "capture")) {
            Result.Success(expected)
        }.assertSuccess())
        assertTrue(app.restored.isEmpty())
    }

    @Test
    fun nativeFocusFailurePreventsAnActionThatCannotSafelyRestoreFocus() = withInput { input ->
        app.focusFailure = SecurityException("Native focus query was denied")
        var actions = 0
        val result = input.preservingFocus(JSONObject().put("operation", "launch")) {
            actions++
            Result.Success(JSONObject())
        }
        assertEquals("focus_unavailable", result.assertFailure().code)
        assertEquals(0, actions)
    }

    @Test
    fun unavailablePreviousFocusDoesNotReplaceTheActionFailure() = withInput { input ->
        val expected = DeviceError("hidden_launch_failed", "The target application is unavailable")
        val result = input.preservingFocus(JSONObject().put("operation", "launch")) {
            Result.Failure(expected)
        }
        assertSame(expected, result.assertFailure())
        assertTrue(app.restored.isEmpty())
    }

    @Test
    fun coordinatesThatOverflowNativePrecisionAreRejected() = withInput { input ->
        val geometry = JSONObject().put("screenWidth", 100).put("screenHeight", 200)
        for (coordinate in listOf("x", "y", "x2", "y2")) {
            val arguments = JSONObject().put("x", 5).put("y", 5).put("durationMs", 20)
                .put(coordinate, 1e100)
            assertEquals("invalid_arguments", input.perform(null, 0, "swipe", arguments, geometry).assertFailure().code)
        }
    }

    @Test
    fun inputOutsideTheDisplayIsRejectedBeforeNativeExecution() = withInput { input ->
        val geometry = JSONObject().put("screenWidth", 100).put("screenHeight", 200)
        for ((x, y) in listOf(-1 to 10, 10 to -1, 100 to 10, 10 to 200)) {
            val arguments = JSONObject().put("x", x).put("y", y).put("durationMs", 20)
            assertEquals("invalid_arguments", input.perform(null, 0, "tap", arguments, geometry).assertFailure().code)
        }
    }

    @Test
    fun aSwipeEndingOutsideTheDisplayIsRejectedBeforeNativeExecution() = withInput { input ->
        val geometry = JSONObject().put("screenWidth", 100).put("screenHeight", 200)
        for ((x, y) in listOf(-1 to 10, 10 to -1, 100 to 10, 10 to 200)) {
            val arguments = JSONObject().put("x", 5).put("y", 5).put("x2", x).put("y2", y).put("durationMs", 20)
            assertEquals("invalid_arguments", input.perform(null, 0, "swipe", arguments, geometry).assertFailure().code)
        }
    }

    @Test
    fun virtualDisplaysRejectActionsThatWouldControlThePhysicalDevice() = withInput { input ->
        val arguments = JSONObject().put("action", "home")
        assertEquals("unsupported_action", input.perform(null, 4, "press", arguments, JSONObject()).assertFailure().code)
    }

    @Test
    fun unknownActionsAreRejected() = withInput { input ->
        assertEquals("invalid_arguments", input.perform(null, 0, "unknown", null, JSONObject()).assertFailure().code)
        assertEquals("invalid_arguments", input.perform(null, 0, "press", JSONObject().put("action", "unknown"), JSONObject()).assertFailure().code)
    }

    @Test
    fun physicalNavigationUsesTheRequestedKeyAndDisplay() = withInput { input ->
        for ((action, key) in listOf("back" to "4", "home" to "3", "recents" to "187")) {
            input.perform(null, 0, "press", JSONObject().put("action", action), JSONObject()).assertSuccess()
            assertEquals(listOf("input", "-d", "0", "keyevent", key), app.commands.last())
        }
        assertEquals(3, app.commands.size)
        assertTrue(app.cancelled.isEmpty())
    }

    @Test
    fun physicalStatusBarActionsUseTheirNativeCommands() = withInput { input ->
        for ((action, command) in listOf("notifications" to "expand-notifications", "quick-settings" to "expand-settings")) {
            input.perform(null, 0, "press", JSONObject().put("action", action), JSONObject()).assertSuccess()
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
            assertSame(failure, input.perform(null, 0, "press", JSONObject().put("action", action), JSONObject()).assertFailure())
        }
        assertEquals(3, app.commands.size)
        assertTrue(app.cancelled.isEmpty())
    }

    @Test
    fun aFailedSwipeCancelsUncertainNativeTouchOnTheSameDisplay() = withInput { input ->
        val failure = DeviceError("adb_failed", "Input timed out after injection")
        app.commandResult = Result.Failure(failure)
        val arguments = JSONObject().put("x", 5).put("y", 10).put("x2", 20).put("y2", 30).put("durationMs", 40)
        val geometry = JSONObject().put("screenWidth", 100).put("screenHeight", 200)
        assertSame(failure, input.perform(null, 0, "swipe", arguments, geometry).assertFailure())
        assertEquals(listOf(listOf("input", "-d", "0", "swipe", "5.0", "10.0", "20.0", "30.0", "40")), app.commands)
        assertEquals(listOf(CancelledGesture(0, MotionEvent.ACTION_CANCEL, 20f, 30f, InputDevice.SOURCE_TOUCHSCREEN)), app.cancelled)
    }

    @Test
    fun aCompletedSwipeDoesNotCancelItsFinishedTouch() = withInput { input ->
        val arguments = JSONObject().put("x", 5).put("y", 10).put("x2", 20).put("y2", 30).put("durationMs", 40)
        val geometry = JSONObject().put("screenWidth", 100).put("screenHeight", 200)
        input.perform(null, 0, "swipe", arguments, geometry).assertSuccess()
        assertEquals(listOf(listOf("input", "-d", "0", "swipe", "5.0", "10.0", "20.0", "30.0", "40")), app.commands)
        assertTrue(app.cancelled.isEmpty())
    }

    @Test
    fun failedGestureCleanupPreservesTheOriginalInputFailure() = withInput { input ->
        val failure = DeviceError("adb_failed", "Input timed out after injection")
        app.commandResult = Result.Failure(failure)
        app.cancelFailure = SecurityException("Touch cancellation was denied")
        val arguments = JSONObject().put("x", 5).put("y", 10).put("x2", 20).put("y2", 30).put("durationMs", 40)
        val geometry = JSONObject().put("screenWidth", 100).put("screenHeight", 200)
        assertSame(failure, input.perform(null, 0, "swipe", arguments, geometry).assertFailure())
        assertEquals(1, app.cancelled.size)
        assertEquals(1, app.commands.size)
    }

    private fun recovery() = Bundle().apply {
        putInt("focusTask", 7)
        putInt("controlledDisplay", 4)
        putInt("controlledTask", 41)
    }

    private fun root(id: Int, displayId: Int): Any = Class.forName("android.app.ActivityTaskManager\$RootTaskInfo")
        .getConstructor().newInstance().apply {
            javaClass.getField("taskId").setInt(this, id)
            javaClass.getField("displayId").setInt(this, displayId)
        }

    private fun task(id: Int, displayId: Int) = ActivityManager.RunningTaskInfo().apply {
        taskId = id
        javaClass.getField("displayId").setInt(this, displayId)
    }

    private fun withInput(block: (HiddenInputController) -> Unit) {
        val tasks = HiddenTasks.create().assertSuccess()
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            HiddenDisplayController(app, tasks, Handler(Looper.getMainLooper()), executor, "com.example/.InputMethod", mockk<(JSONObject) -> Unit> { every { this@mockk.invoke(any<JSONObject>()) } returns Unit }).use { displays ->
                block(HiddenInputController(app, tasks, displays, "com.example", mockk<(Array<out String>) -> Result<String, DeviceError>> { every { this@mockk.invoke(any<Array<out String>>()) } answers { app.command(firstArg()) } }))
            }
        } finally {
            executor.shutdownNow()
        }
    }

    data class CancelledGesture(val displayId: Int, val action: Int, val x: Float, val y: Float, val source: Int)

    class NativeApplication : Application() {
        val commands = mutableListOf<List<String>>()
        var commandResult: Result<String, DeviceError> = Result.Success("")
        val cancelled = mutableListOf<CancelledGesture>()
        var cancelFailure: RuntimeException? = null

        fun command(arguments: Array<out String>): Result<String, DeviceError> {
            commands.add(arguments.toList())
            return commandResult
        }

        var focused: Any? = null
        var focusFailure: RuntimeException? = null
        var taskFailure: RuntimeException? = null
        var restoreFailure: RuntimeException? = null
        var currentTasks = emptyList<ActivityManager.RunningTaskInfo>()
        val restored = mutableListOf<Int>()
        val service: Any by lazy {
            val type = Class.forName("android.app.IActivityTaskManager")
            mockNativeService(type, setOf("getFocusedRootTaskInfo", "getTasks", "setFocusedRootTask")) { method, arguments ->
                when (method.name) {
                    "getFocusedRootTaskInfo" -> { focusFailure?.let { throw it }; focused }
                    "getTasks" -> { taskFailure?.let { throw it }; currentTasks }
                    "setFocusedRootTask" -> { restoreFailure?.let { throw it }; restored.add(arguments[0] as Int); null }
                    else -> throw AssertionError("Unexpected task operation ${method.name}")
                }
            }
        }
    }

}
