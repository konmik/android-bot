package com.zoffl.mybot.device

import org.junit.After
import org.junit.Before
import io.mockk.unmockkStatic
import io.mockk.every
import io.mockk.mockk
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
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.device.HiddenDisplayController
import com.zoffl.mybot.gateway.device.HiddenTasks
import com.zoffl.mybot.stateful.device.HiddenTarget

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = HiddenDisplayBoundaryTest.NativeApplication::class)
class HiddenDisplayBoundaryTest {
    @Before
    fun mockNativeServiceAccess() {
        mockNativeStatic("android.app.ActivityTaskManager", "getService") { (RuntimeEnvironment.getApplication() as NativeApplication).service }
    }

    @After
    fun releaseNativeServiceMocks() {
        unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
    }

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
                executor, "com.example/.InputMethod", mockk<(JSONObject) -> Unit> { every { this@mockk.invoke(any<JSONObject>()) } returns Unit }).use { controller -> block(controller, target) }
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
            mockNativeService(type, setOf("getTasks")) { method, _ ->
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


}
