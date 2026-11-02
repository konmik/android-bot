package com.zoffl.mybot.device

import android.app.ActivityManager
import android.app.Application
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.view.Display
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import com.zoffl.mybot.gateway.device.HiddenDisplayController
import com.zoffl.mybot.gateway.device.HiddenTasks
import com.zoffl.mybot.stateful.device.HiddenTarget

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = HiddenDisplayBoundaryTest.NativeApplication::class,
    shadows = [HiddenDisplayBoundaryTest.NativeTaskManager::class])
class HiddenDisplayBoundaryTest {
    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication

    @Test
    fun describesTheActualDisplayAndTheSelectedTask() = withTarget { controller, target ->
        target.recordTask(41, selected = true)
        val value = controller.describe(target).assertSuccess()
        assertEquals(target.state.value.displayId, value.getInt("displayId"))
        assertEquals(640, value.getInt("screenWidth"))
        assertEquals(480, value.getInt("screenHeight"))
        assertEquals(41, value.getInt("taskId"))
    }

    @Test
    fun aRemovedDisplayCannotBeDescribed() = withTarget { controller, target ->
        target.close()
        assertEquals("display_unavailable", controller.describe(target).assertFailure().code)
    }

    @Test
    fun aDisplayWithoutAnAppTaskCannotBeControlled() = withTarget { controller, target ->
        assertEquals("hidden_target_required", controller.guard(target).assertFailure().code)
    }

    @Test
    fun aTaskOnTheHiddenDisplayCanBeControlled() = withTarget { controller, target ->
        app.currentTasks = listOf(task(41, target.state.value.displayId))
        controller.guard(target).assertSuccess()
    }

    @Test
    fun movingATrackedTaskToTheMainDisplayProtectsTheUserFromFurtherControl() = withTarget { controller, target ->
        target.recordTask(41, selected = true)
        app.currentTasks = listOf(task(41, Display.DEFAULT_DISPLAY))
        assertEquals("user_takeover", controller.guard(target).assertFailure().code)
        assertTrue(target.state.value.takenOver)
    }

    @Test
    fun anAlreadyTakenOverDisplayCannotBeControlledAgain() = withTarget { controller, target ->
        target.takeOver()
        app.currentTasks = listOf(task(41, target.state.value.displayId))
        assertEquals("user_takeover", controller.guard(target).assertFailure().code)
    }

    @Test
    fun nativeTaskQueryFailuresAreReturnedToTheCaller() = withTarget { controller, target ->
        app.queryFailure = SecurityException("The task service refused the shell request")
        assertEquals("adb_failed", controller.guard(target).assertFailure().code)
    }

    private fun task(id: Int, displayId: Int) = ActivityManager.RunningTaskInfo().apply {
        taskId = id
        javaClass.getField("displayId").setInt(this, displayId)
    }

    private fun withTarget(block: (HiddenDisplayController, HiddenTarget) -> Unit) {
        val reader = ImageReader.newInstance(640, 480, PixelFormat.RGBA_8888, 2)
        val display = app.getSystemService(DisplayManager::class.java)
            .createVirtualDisplay("Hidden display test", 640, 480, 160, reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC)
        val target = HiddenTarget(display, reader)
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            HiddenDisplayController(app, HiddenTasks.create().assertSuccess(), Handler(Looper.getMainLooper()),
                executor, "com.example/.InputMethod", {}).use { controller -> block(controller, target) }
        } finally {
            if (!target.state.value.released) target.close()
            executor.shutdownNow()
        }
    }

    class NativeApplication : Application() {
        var currentTasks = emptyList<ActivityManager.RunningTaskInfo>()
        var queryFailure: RuntimeException? = null
        val service: Any by lazy {
            val type = Class.forName("android.app.IActivityTaskManager")
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
                when (method.name) {
                    "getTasks" -> {
                        queryFailure?.let { throw it }
                        currentTasks
                    }
                    else -> throw AssertionError("Unexpected task operation ${method.name}")
                }
            }
        }
    }

    @Implements(className = "android.app.ActivityTaskManager")
    class NativeTaskManager {
        companion object {
            @JvmStatic
            @Implementation
            fun getService(): Any = (RuntimeEnvironment.getApplication() as NativeApplication).service
        }
    }
}
