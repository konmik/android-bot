package com.zoffl.mybot.device

import org.junit.After
import io.mockk.mockkObject
import io.mockk.unmockkStatic
import io.mockk.unmockkObject
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.every
import io.mockk.mockk
import android.app.ActivityManager
import android.app.Application
import android.companion.CompanionDeviceManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.time.Duration
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
import org.robolectric.shadows.ShadowServiceManager
import org.robolectric.shadows.ShadowSystemClock
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.HiddenDisplayController
import com.zoffl.mybot.gateway.device.HiddenInputController
import com.zoffl.mybot.gateway.device.HiddenTasks

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34, 35, 37], application = HiddenDisplayLifecycleTest.NativeApplication::class)
class HiddenDisplayLifecycleTest {
    @Before
    fun mockNativeServiceAccess() {
        mockkObject(app)
        every { app.getSystemService(any<String>()) } answers {
            if (firstArg<String>() == Context.COMPANION_DEVICE_SERVICE) app.companionServiceFailure?.let { throw it }
            callOriginal()
        }
        val service = app.service
        mockNativeStatic("android.app.ActivityTaskManager", "getService") { service }
    }

    @After
    fun releaseNativeServiceMocks() {
        unmockkObject(app)
        unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
        unmockkConstructor(VirtualDisplay::class)
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication
    private val component = ComponentName("com.example.hidden", "com.example.hidden.MainActivity")
    private val displayManager get() = app.getSystemService(DisplayManager::class.java)
    private val companions get() = shadowOf(app.getSystemService(CompanionDeviceManager::class.java))

    @Before
    fun provideAnInstalledAppAndAnAuthorizedShellAssociation() {
        ShadowProcess.setUid(2000)
        val intent = Intent(Intent.ACTION_MAIN).setComponent(component)
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = component.packageName; name = component.className }
        })
        companions.addAssociation(AssociationInfoBuilder.newBuilder().setId(9).setPackageName("com.android.shell")
            .setDeviceMacAddress("02:00:00:00:4d:42").build())
    }

    @Test
    fun aLaunchOwnsARealDisplayAndSelectsItsAppTask() = withController { controller, _, _ ->
        val result = controller.launchChecked("first", launchArgs()).assertSuccess()
        assertTrue(result.getBoolean("hidden"))
        val target = controller.owned("first")!!
        assertEquals(result.getInt("displayId"), target.state.value.displayId)
        assertEquals(41, result.getInt("taskId"))
        assertNotNull(displayManager.getDisplay(target.state.value.displayId))
        assertNull(controller.owned("second"))
    }

    @Test
    fun theSameOwnerReusesItsDisplayAndContinuesTheExistingTask() = withController { controller, _, _ ->
        val first = controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = controller.owned("first")!!
        assertSame(target, controller.owned("first", first.getLong("generation")))
        val next = controller.launchChecked("first", launchArgs()).assertSuccess()
        assertTrue(next.getLong("generation") > first.getLong("generation"))
        assertNull(controller.owned("first", first.getLong("generation")))
        assertSame(target, controller.owned("first", next.getLong("generation")))
        assertSame(target, controller.owned("first"))
        assertTrue(app.launchIntents.first().flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0)
        assertEquals(0, app.launchIntents.last().flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    }

    @Test
    fun anotherOwnerCannotStealAnActiveDisplay() = withController { controller, _, _ ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = controller.owned("first")!!
        assertEquals("busy", controller.launchChecked("second", launchArgs()).assertFailure().code)
        assertSame(target, controller.owned("first"))
        assertEquals(1, app.launchIntents.size)
        assertFalse(target.state.value.released)
    }

    @Test
    fun anIdleDisplayCanBeReusedWithoutBeingDestroyedByItsOldExpiry() = withController { controller, scheduler, _ ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = controller.owned("first")!!
        controller.releaseOwner("first")
        assertNull(controller.owned("first"))
        scheduler.advanceBy(30_000)
        controller.launchChecked("second", launchArgs()).assertSuccess()
        assertSame(target, controller.owned("second"))
        scheduler.advanceBy(30_000)
        assertNotNull(displayManager.getDisplay(target.state.value.displayId))
        assertFalse(target.state.value.released)
        controller.releaseOwner("second")
        scheduler.advanceBy(59_999)
        assertFalse(target.state.value.released)
        scheduler.advanceBy(1)
        assertTrue(target.state.value.released)
        assertNull(displayManager.getDisplay(target.state.value.displayId))
    }

    @Test
    fun releasingAnUnknownOwnerKeepsTheActiveDisplay() = withController { controller, scheduler, _ ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = controller.owned("first")!!
        controller.releaseOwner("unknown")
        scheduler.advanceBy(60_000)
        assertSame(target, controller.owned("first"))
        assertFalse(target.state.value.released)
    }

    @Test
    fun closingTheControllerImmediatelyReleasesItsDisplay() = withController { controller, scheduler, _ ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = controller.owned("first")!!
        controller.releaseOwner("first")
        controller.close()
        assertTrue(target.state.value.released)
        assertNull(displayManager.getDisplay(target.state.value.displayId))
        scheduler.advanceBy(60_000)
        controller.close()
        assertNull(controller.owned("first"))
    }

    @Test
    fun movingTheAppToTheMainDisplayStopsControlAndNotifiesItsOwner() = withController { controller, _, events ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = controller.owned("first")!!
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        controller.monitor()
        assertTrue(target.state.value.takenOver)
        assertTrue(target.state.value.released)
        assertNull(controller.owned("first"))
        assertEquals("takeover", events.single().getString("event"))
        assertEquals("first", events.single().getString("owner"))
    }

    @Test
    fun monitoringRecordsAdditionalTasksOnTheHiddenDisplay() = withController { controller, _, events ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = controller.owned("first")!!
        app.currentTasks = app.currentTasks + ActivityManager.RunningTaskInfo().apply {
            taskId = 42
            javaClass.getField("displayId").setInt(this, target.state.value.displayId)
        }
        controller.monitor()
        assertEquals(setOf(41, 42), target.state.value.taskIds)
        assertTrue(events.isEmpty())
    }

    @Test
    fun losingAccessToTasksStopsControlAndReleasesTheDisplay() = withController { controller, _, events ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = controller.owned("first")!!
        app.queryFailure = SecurityException("Task access revoked")
        controller.monitor()
        assertTrue(target.state.value.released)
        assertNull(controller.owned("first"))
        assertEquals("first", events.single().getString("owner"))
    }

    @Test
    @Config(sdk = [37])
    fun nativeDisplayReleaseFailureStillStopsControlAndReportsTakeoverOnce() = withController { controller, _, events ->
        mockkConstructor(VirtualDisplay::class)
        every { anyConstructed<VirtualDisplay>().release() } answers {
            callOriginal()
            throw IllegalStateException("Display service failed after releasing the display")
        }
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = controller.owned("first")!!
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        controller.monitor()
        assertTrue(target.state.value.takenOver)
        assertTrue(target.state.value.released)
        assertNull(controller.owned("first"))
        assertEquals("first", events.single().getString("owner"))
        controller.monitor()
        assertEquals(1, events.size)
    }

    @Test
    fun aRejectedNativeLaunchReleasesItsOwnerAndExpiresTheUnusedDisplay() = withController { controller, scheduler, _ ->
        app.launchError = DeviceError("adb_failed", "Activity launch denied")
        assertEquals("hidden_launch_failed", controller.launchChecked("first", launchArgs()).assertFailure().code)
        assertNull(controller.owned("first"))
        val display = displayManager.displays.single { it.displayId != 0 }
        scheduler.advanceBy(60_000)
        assertNull(displayManager.getDisplay(display.displayId))
    }

    @Test
    fun aThrownNativeLaunchReleasesItsOwnerAndAllowsRetry() = withController { controller, scheduler, _ ->
        for (exception in listOf(IllegalStateException("Activity service disconnected"), IllegalStateException())) {
            app.launchException = exception
            val failure = controller.launchChecked("first", launchArgs()).assertFailure()
            assertEquals("hidden_launch_failed", failure.code)
            assertEquals(exception.message ?: "Hidden app launch failed.", failure.message)
            assertNull(controller.owned("first"))
            val display = displayManager.displays.single { it.displayId != 0 }
            scheduler.advanceBy(60_000)
            assertNull(displayManager.getDisplay(display.displayId))
        }
        app.launchException = null
        controller.launchChecked("first", launchArgs()).assertSuccess()
        assertNotNull(controller.owned("first"))
    }

    @Test
    fun aCompanionServiceFailureDoesNotAllocateADisplayAndAllowsRetry() = withController { controller, _, _ ->
        for (exception in listOf(SecurityException("Companion service denied access"), SecurityException())) {
            app.companionServiceFailure = exception
            val failure = controller.launchChecked("first", launchArgs()).assertFailure()
            assertEquals("hidden_launch_failed", failure.code)
            assertEquals(exception.message ?: "Hidden display creation failed.", failure.message)
            assertNull(controller.owned("first"))
            assertEquals(listOf(0), displayManager.displays.map { it.displayId })
        }
        app.companionServiceFailure = null
        controller.launchChecked("first", launchArgs()).assertSuccess()
        assertNotNull(controller.owned("first"))
    }

    @Test
    fun aMissingVirtualDeviceServiceReturnsAnActionFailureWithoutAllocatingADisplay() = withController { controller, _, _ ->
        ShadowServiceManager.setServiceAvailability("virtualdevice", false)
        assertEquals("hidden_launch_failed", controller.launchChecked("first", launchArgs()).assertFailure().code)
        assertNull(controller.owned("first"))
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun anAbsentAssociationIsCreatedBeforeTheDisplay() = withController { controller, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        companions.addAssociation(AssociationInfoBuilder.newBuilder().setId(8).setPackageName("com.android.shell")
            .setDeviceMacAddress("02:00:00:00:00:01").build())
        app.authorizeAssociation = true
        controller.launchChecked("first", launchArgs()).assertSuccess()
        assertNotNull(controller.owned("first"))
        assertTrue(app.commands.any { it.take(3) == listOf("cmd", "companiondevice", "associate") })
    }

    @Test
    fun failingToAuthorizeAnAssociationDoesNotAllocateADisplay() = withController { controller, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        assertEquals("hidden_launch_failed", controller.launchChecked("first", launchArgs()).assertFailure().code)
        assertNull(controller.owned("first"))
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun aRejectedAssociationCommandPreservesTheNativeFailure() = withController { controller, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        app.associationError = DeviceError("adb_failed", "Association denied")
        assertEquals(app.associationError, controller.launchChecked("first", launchArgs()).assertFailure())
        assertNull(controller.owned("first"))
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun aDisplaySetupFailureReleasesResourcesAndAllowsRetry() = withController { controller, _, _ ->
        ShadowServiceManager.setServiceAvailability("window", false)
        assertEquals("hidden_launch_failed", controller.launchChecked("first", launchArgs()).assertFailure().code)
        assertNull(controller.owned("first"))
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
        ShadowServiceManager.setServiceAvailability("window", true)
        controller.launchChecked("first", launchArgs()).assertSuccess()
        assertNotNull(controller.owned("first"))
    }

    @Test
    fun anExpiredDisplayIsRecreatedForTheNextOwner() = withController { controller, scheduler, _ ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val previous = controller.owned("first")!!
        controller.releaseOwner("first")
        scheduler.advanceBy(60_000)
        controller.launchChecked("second", launchArgs()).assertSuccess()
        val next = controller.owned("second")!!
        assertTrue(previous.state.value.released)
        assertTrue(previous.state.value.displayId != next.state.value.displayId)
        assertFalse(next.state.value.released)
        assertNotNull(displayManager.getDisplay(next.state.value.displayId))
    }

    @Test
    fun aLaunchReplacesATakenOverDisplayBeforeStartingTheNextApp() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchArgs()).assertSuccess()
        val previous = controller.owned("first")!!
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        val replacement = controller.launchChecked("first", launchArgs()).assertSuccess()
        assertEquals(first.getLong("generation"), events.single().getLong("generation"))
        assertTrue(replacement.getLong("generation") > events.single().getLong("generation"))
        val next = controller.owned("first")!!
        assertTrue(previous.state.value.takenOver)
        assertTrue(previous.state.value.released)
        assertTrue(previous.state.value.displayId != next.state.value.displayId)
        assertEquals("first", events.single().getString("owner"))
    }

    @Test
    fun aFailedTakeoverNotificationStillReleasesTheDisplay() = withController { controller, _, _ ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = controller.owned("first")!!
        app.notificationFailure = IllegalStateException("The client disconnected")
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        controller.monitor()
        assertTrue(target.state.value.released)
        assertNull(controller.owned("first"))
        assertNull(displayManager.getDisplay(target.state.value.displayId))
    }

    @Test
    fun aMissingApplicationDoesNotAllocateADisplay() = withController { controller, _, _ ->
        val args = JSONObject().put("action", "com.missing.OPEN")
        assertEquals("hidden_launch_failed", controller.launchChecked("first", args).assertFailure().code)
        assertTrue(app.commands.isEmpty())
        assertNull(controller.owned("first"))
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun unrelatedAndIncompleteTasksDoNotReplaceTheSelectedAppTask() = withController { controller, _, _ ->
        app.includeUnrelatedTasks = true
        val value = controller.launchChecked("first", launchArgs()).assertSuccess()
        assertEquals(41, value.getInt("taskId"))
        assertEquals(setOf(40, 41, 43), controller.owned("first")!!.state.value.taskIds)
    }

    @Test
    fun aTaskQueryFailureBeforeRelaunchPreservesTheExistingOwner() = withController { controller, _, _ ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = checkNotNull(controller.owned("first"))
        app.queryFailure = SecurityException("Task access revoked")
        assertEquals("adb_failed", controller.launchChecked("first", launchArgs()).assertFailure().code)
        assertSame(target, controller.owned("first"))
        assertFalse(target.state.value.released)
        assertEquals(1, app.launchIntents.size)
        app.queryFailure = null
        controller.launchChecked("first", launchArgs()).assertSuccess()
        assertSame(target, controller.owned("first"))
    }

    @Test
    fun aTaskQueryFailureAfterLaunchReleasesItsOwnerAndExpiresTheDisplay() = withController { controller, scheduler, _ ->
        app.queryFailure = SecurityException("Task access revoked")
        assertEquals("adb_failed", controller.launchChecked("first", launchArgs()).assertFailure().code)
        assertNull(controller.owned("first"))
        val display = displayManager.displays.single { it.displayId != 0 }
        scheduler.advanceBy(60_000)
        assertNull(displayManager.getDisplay(display.displayId))
        app.queryFailure = null
        controller.launchChecked("second", launchArgs()).assertSuccess()
        assertNotNull(controller.owned("second"))
    }

    @Test
    fun aDisplayRemovedDuringLaunchCannotBeReportedAsReady() = withController { controller, scheduler, _ ->
        app.removeDisplayOnQuery = true
        assertEquals("display_unavailable", controller.launchChecked("first", launchArgs()).assertFailure().code)
        assertNull(controller.owned("first"))
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
        scheduler.advanceBy(60_000)
        controller.launchChecked("second", launchArgs()).assertSuccess()
        assertNotNull(controller.owned("second"))
    }

    @Test
    @Config(sdk = [37])
    fun failedInputOnAMovedTaskReportsTakeoverAndReleasesTheDisplay() = withController { controller, _, events ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = checkNotNull(controller.owned("first"))
        app.focused = focusedTask(7, 0)
        val input = HiddenInputController(app, HiddenTasks.create().assertSuccess(), controller, "com.example")
        val result = input.preservingFocus(JSONObject().put("operation", "type").put("owner", "first")) {
            app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
            Result.Failure(DeviceError("display_unavailable", "The app moved during input"))
        }
        assertEquals("user_takeover", result.assertFailure().code)
        assertTrue(target.state.value.released)
        assertNull(controller.owned("first"))
        assertTrue(app.restored.isEmpty())
        assertEquals("first", events.single().getString("owner"))
    }

    @Test
    @Config(sdk = [37])
    fun successfulInputRestoresThePreviouslyFocusedTask() = withController { controller, _, _ ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = checkNotNull(controller.owned("first"))
        app.focused = focusedTask(7, 0)
        val input = HiddenInputController(app, HiddenTasks.create().assertSuccess(), controller, "com.example")
        val response = JSONObject().put("typed", true)
        val result = input.preservingFocus(JSONObject().put("operation", "type").put("owner", "first")) {
            app.focused = focusedTask(41, target.state.value.displayId)
            Result.Success(response)
        }
        assertSame(response, result.assertSuccess())
        assertEquals(listOf(7), app.restored)
        assertSame(target, controller.owned("first"))
        assertFalse(target.state.value.released)
    }

    @Test
    @Config(sdk = [37])
    fun focusRestorationFailureDoesNotReplaceAnInputFailure() = withController { controller, _, _ ->
        controller.launchChecked("first", launchArgs()).assertSuccess()
        val target = checkNotNull(controller.owned("first"))
        val input = HiddenInputController(app, HiddenTasks.create().assertSuccess(), controller, "com.example")
        app.restoreFailure = SecurityException("Focus restoration denied")
        val inputFailure = DeviceError("input_failed", "The input connection was closed")
        for (failure in listOf(null, inputFailure)) {
            app.focused = focusedTask(7, 0)
            val result = input.preservingFocus(JSONObject().put("operation", "type").put("owner", "first")) {
                app.focused = focusedTask(41, target.state.value.displayId)
                if (failure == null) Result.Success(JSONObject()) else Result.Failure(failure)
            }
            if (failure == null) assertEquals("focus_unavailable", result.assertFailure().code)
            else assertSame(inputFailure, result.assertFailure())
        }
        assertEquals(listOf(7, 7), app.restored)
        assertSame(target, controller.owned("first"))
    }

    private fun focusedTask(id: Int, displayId: Int): Any = Class.forName("android.app.ActivityTaskManager\$RootTaskInfo")
        .getConstructor().newInstance().apply {
            javaClass.getField("taskId").setInt(this, id)
            javaClass.getField("displayId").setInt(this, displayId)
        }

    private fun launchArgs() = JSONObject().put("action", Intent.ACTION_MAIN).put("component", component.flattenToString())

    private fun withController(block: (HiddenDisplayController, VirtualScheduler, MutableList<JSONObject>) -> Unit) {
        val scheduler = VirtualScheduler()
        val events = mutableListOf<JSONObject>()
        val shell = mockk<(Array<out String>) -> Result<String, DeviceError>> { every { this@mockk.invoke(any<Array<out String>>()) } answers {
val args = arg<Array<out String>>(0)
app.commands.add(args.toList())
            if (args[0] == "cmd") {
                if (app.authorizeAssociation) companions.addAssociation(AssociationInfoBuilder.newBuilder().setId(10)
                    .setPackageName("com.android.shell").setDeviceMacAddress("02:00:00:00:4d:42").build())
                app.associationError?.let { return@answers Result.Failure(it) }
            }
            if (args[0] == "am") {
                app.launchException?.let { throw it }
                app.launchError?.let { return@answers Result.Failure(it) }
                app.launchIntents.add(Intent.parseUri(args[5], Intent.URI_INTENT_SCHEME))
                val unrelated = if (app.includeUnrelatedTasks) listOf(ActivityManager.RunningTaskInfo().apply {
                    taskId = 39
                    javaClass.getField("displayId").setInt(this, 0)
                }, ActivityManager.RunningTaskInfo().apply {
                    taskId = 40
                    javaClass.getField("displayId").setInt(this, args[4].toInt())
                }, ActivityManager.RunningTaskInfo().apply {
                    taskId = 43
                    topActivity = ComponentName("com.example.other", "com.example.other.MainActivity")
                    javaClass.getField("displayId").setInt(this, args[4].toInt())
                }) else emptyList()
                app.currentTasks = unrelated + ActivityManager.RunningTaskInfo().apply {
                    taskId = 41
                    topActivity = component
                    javaClass.getField("displayId").setInt(this, args[4].toInt())
                }
            }
            Result.Success("")
} }
        try {
            HiddenDisplayController(app, HiddenTasks.create().assertSuccess(), Handler(Looper.getMainLooper()), scheduler.mock,
                "com.example/.InputMethod", mockk<(JSONObject) -> Unit> { every { this@mockk.invoke(any<JSONObject>()) } answers {
val event = arg<JSONObject>(0)
app.notificationFailure?.let { throw it }
                    events.add(event)
} }, shell).use { block(it, scheduler, events) }
        } finally { scheduler.mock.shutdownNow() }
    }

    class VirtualScheduler {
        private val pending = mutableListOf<Pair<FutureTask<Unit>, Long>>()
        val mock = mockk<ScheduledThreadPoolExecutor> {
            every { schedule(any<Runnable>(), any<Long>(), any<TimeUnit>()) } answers {
                val task = FutureTask<Unit>(firstArg<Runnable>(), Unit)
                val deadline = SystemClock.elapsedRealtime() + thirdArg<TimeUnit>().toMillis(secondArg())
                pending.add(task to deadline)
                mockk<ScheduledFuture<Unit>> {
                    every { cancel(any<Boolean>()) } answers { task.cancel(firstArg()) }
                    every { isCancelled } answers { task.isCancelled }
                    every { isDone } answers { task.isDone }
                    every { getDelay(any<TimeUnit>()) } answers {
                        firstArg<TimeUnit>().convert(deadline - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS)
                    }
                }
            }
            every { shutdownNow() } returns emptyList()
        }

        fun advanceBy(milliseconds: Long) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(milliseconds))
            val ready = pending.filter { it.second <= SystemClock.elapsedRealtime() }
            pending.removeAll(ready.toSet())
            ready.forEach { it.first.run() }
        }
    }

    class NativeApplication : Application() {
        var currentTasks = emptyList<ActivityManager.RunningTaskInfo>()
        var queryFailure: RuntimeException? = null
        var focused: Any? = null
        var restoreFailure: RuntimeException? = null
        val restored = mutableListOf<Int>()
        var removeDisplayOnQuery = false
        var notificationFailure: RuntimeException? = null
        var includeUnrelatedTasks = false
        var launchError: DeviceError? = null
        var launchException: RuntimeException? = null
        var companionServiceFailure: RuntimeException? = null
        var associationError: DeviceError? = null
        var authorizeAssociation = false
        val launchIntents = mutableListOf<Intent>()
        val commands = mutableListOf<List<String>>()
        val service: Any by lazy {
            val type = Class.forName("android.app.IActivityTaskManager")
            mockNativeService(type, setOf("getFocusedRootTaskInfo", "setFocusedRootTask", "getTasks")) { method, arguments ->
                when (method.name) {
                    "getFocusedRootTaskInfo" -> focused
                    "setFocusedRootTask" -> {
                        restored.add(arguments[0] as Int)
                        restoreFailure?.let { throw it }
                        null
                    }
                    "getTasks" -> {
                        queryFailure?.let { throw it }
                        if (removeDisplayOnQuery) {
                            removeDisplayOnQuery = false
                            currentTasks.map { it.javaClass.getField("displayId").getInt(it) }
                                .filter { it != 0 }.distinct().forEach(ShadowDisplayManager::removeDisplay)
                        }
                        currentTasks
                    }
                    else -> throw AssertionError("Unexpected task operation ${method.name}")
                }
            }
        }
    }


}
