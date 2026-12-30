package com.zoffl.android.bot.device

import android.app.ActivityManager
import android.app.Application
import android.companion.CompanionDeviceManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.view.Display
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.HiddenDisplayLaunch
import com.zoffl.android.bot.gateway.device.HiddenPreviewProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.HiddenVirtualDisplayGateway
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AssociationInfoBuilder
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowProcess

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = HiddenDisplayBoundaryTest.NativeApplication::class)
class HiddenDisplayBoundaryTest {
    private val component = ComponentName("com.example.hidden", "com.example.hidden.MainActivity")

    @Before
    fun mockNativeServiceAccess() {
        ShadowProcess.setUid(2000)
        mockNativeStatic("android.app.ActivityTaskManager", "getService") {
            (RuntimeEnvironment.getApplication() as NativeApplication).service
        }
        val intent = Intent(Intent.ACTION_MAIN).setComponent(component)
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = component.packageName; name = component.className }
        })
        shadowOf(app.getSystemService(CompanionDeviceManager::class.java)).addAssociation(
            AssociationInfoBuilder.newBuilder().setId(9).setPackageName("com.android.shell")
                .setDeviceMacAddress("02:00:00:00:4d:42")
                .setDeviceProfile("android.app.role.COMPANION_DEVICE_APP_STREAMING").build(),
        )
    }

    @After
    fun releaseNativeServiceMocks() {
        unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication

    @Test
    fun describesTheActualDisplayAndTheSelectedTask() = withTarget { session, launch ->
        val value = session.describeDisplay("owner", launch.generation, true).assertSuccess()
        assertEquals(launch.geometry.displayId, value.geometry.displayId)
        assertEquals(launch.geometry.screenWidth, value.geometry.screenWidth)
        assertEquals(launch.geometry.screenHeight, value.geometry.screenHeight)
        assertEquals(41, value.taskId)
    }

    @Test
    fun aRemovedDisplayCannotBeDescribed() = withTarget { session, launch ->
        ShadowDisplayManager.removeDisplay(launch.geometry.displayId)
        assertEquals("display_unavailable", session.describeDisplay("owner", launch.generation, true).assertFailure().code)
    }

    @Test
    fun aDisplayWithoutAnAppTaskCannotBeControlled() = withTarget { session, launch ->
        app.currentTasks = emptyList()
        assertEquals("hidden_target_required", session.verifyDisplayOwnership("owner", launch.generation, true).assertFailure().code)
    }

    @Test
    fun aTaskOnTheHiddenDisplayCanBeControlled() = withTarget { session, launch ->
        app.currentTasks = listOf(task(41, launch.geometry.displayId))
        session.verifyDisplayOwnership("owner", launch.generation, true).assertSuccess()
    }

    @Test
    fun staleOwnerOrGenerationIsRejectedByGuard() = withTarget { session, launch ->
        assertEquals("hidden_target_required", session.verifyDisplayOwnership("other", launch.generation, true).assertFailure().code)
        assertEquals("hidden_target_required", session.verifyDisplayOwnership("owner", launch.generation + 1, true).assertFailure().code)
    }

    @Test
    fun movingATrackedTaskToTheMainDisplayProtectsTheUserFromFurtherControl() = withTarget { session, launch ->
        app.currentTasks = listOf(task(41, Display.DEFAULT_DISPLAY))
        assertEquals("user_takeover", session.verifyDisplayOwnership("owner", launch.generation, true).assertFailure().code)
        assertEquals("hidden_target_required", session.describeDisplay("owner", launch.generation, true).assertFailure().code)
    }

    @Test
    fun nativeTaskQueryFailuresAreReturnedToTheCaller() = withTarget { session, launch ->
        app.queryFailure = SecurityException("The task service refused the shell request")
        assertEquals("adb_failed", session.verifyDisplayOwnership("owner", launch.generation, true).assertFailure().code)
    }

    private fun task(id: Int, displayId: Int) = ActivityManager.RunningTaskInfo().apply {
        taskId = id
        topActivity = component
        javaClass.getField("displayId").setInt(this, displayId)
    }

    private fun withTarget(block: suspend (HiddenDisplaySession, HiddenDisplayLaunch) -> Unit) = runTest {
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val shell = mockk<HiddenShell> {
            coEvery { run(*anyVararg()) } answers {
                val args = firstArg<Array<String>>()
                if (args.firstOrNull() == "am") app.currentTasks = listOf(task(41, args[4].toInt()))
                Result.Success("")
            }
        }
        val tasks = HiddenTasks(app, dispatchers).also { it.initialize().assertSuccess() }
        val gateway = HiddenVirtualDisplayGateway(app, shell, mockk<HiddenPreviewProviderGateway>(relaxed = true), dispatchers)
        val session = HiddenDisplaySession(tasks, gateway, shell, dispatchers)
        try {
            val launch = session.launchOnVirtualDisplay("owner", IntentLaunchSpec(action = Intent.ACTION_MAIN, component = component.flattenToString())).assertSuccess()
            block(session, launch)
        } finally {
            session.close()
        }
    }

    class NativeApplication : Application() {
        var currentTasks = emptyList<ActivityManager.RunningTaskInfo>()
        var queryFailure: RuntimeException? = null
        val service: Any by lazy {
            val type = Class.forName("android.app.IActivityTaskManager")
            mockNativeService(type, setOf("getTasks", "removeTask")) { method, args ->
                when (method.name) {
                    "getTasks" -> {
                        queryFailure?.let { throw it }
                        currentTasks
                    }
                    "removeTask" -> {
                        val taskId = args[0] as Int
                        currentTasks = currentTasks.filterNot { it.taskId == taskId }
                        true
                    }
                    else -> throw AssertionError("Unexpected task operation ${method.name}")
                }
            }
        }
    }
}
