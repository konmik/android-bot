package com.zoffl.android.bot.device

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import com.zoffl.android.bot.gateway.device.HiddenDisplayController
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockkConstructor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplayManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34, 35, 37], application = HiddenDisplayNativeApplication::class)
class HiddenDisplayLifecycleTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun mockNativeServiceAccess() = mockHiddenDisplayNativeService()

        @JvmStatic
        @AfterClass
        fun releaseNativeServiceMocks() = releaseHiddenDisplayNativeService()
    }

    @After
    fun releaseDisplayMock() = releaseHiddenDisplayMocks()

    private val app get() = RuntimeEnvironment.getApplication() as HiddenDisplayNativeApplication
    private val component = ComponentName("com.example.hidden", "com.example.hidden.MainActivity")
    private val displayManager get() = app.getSystemService(DisplayManager::class.java)

    @Before
    fun provideAnInstalledAppAndAnAuthorizedShellAssociation() = setupHiddenDisplayApp(app, component)

    private fun launchSpec() = hiddenDisplayLaunchSpec(component)

    private fun withController(
        block: suspend TestScope.(HiddenDisplayController, (Long) -> Unit, MutableList<HiddenTakeoverEvent>) -> Unit,
    ) = withHiddenDisplayController(app, component, block)

    @Test
    fun aLaunchOwnsARealDisplayAndSelectsItsAppTask() = withController { controller, _, _ ->
        val result = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertTrue(result.hidden)
        val described = controller.describeOwner("first", null, true).assertSuccess()
        assertEquals(result.geometry.displayId, described.geometry.displayId)
        assertEquals(41, result.taskId)
        assertNotNull(displayManager.getDisplay(result.geometry.displayId))
        controller.describeOwner("second", null, true).assertFailure()
    }

    @Test
    fun theSameOwnerReusesItsDisplayAndContinuesTheExistingTask() = withController { controller, _, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals(first.geometry.displayId, controller.describeOwner("first", first.generation, true).assertSuccess().geometry.displayId)
        val next = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertTrue(next.generation > first.generation)
        controller.describeOwner("first", first.generation, true).assertFailure()
        assertEquals(first.geometry.displayId, controller.describeOwner("first", next.generation, true).assertSuccess().geometry.displayId)
        assertEquals(first.geometry.displayId, controller.describeOwner("first", null, true).assertSuccess().geometry.displayId)
        assertEquals(1, app.launchIntents.size)
        assertEquals(0, app.launchIntents.first().flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        assertEquals(listOf(41), app.movedTaskIds)
    }

    @Test
    fun sequentialOwnersReuseExistingHiddenTaskWithoutCreatingDuplicates() = withController { controller, _, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.releaseOwner("first")
        val second = controller.launchChecked("second", launchSpec()).assertSuccess()
        assertEquals(first.geometry.displayId, second.geometry.displayId)
        assertEquals(first.taskId, second.taskId)
        assertEquals(1, app.launchIntents.size)
        assertEquals(listOf(41), app.movedTaskIds)
    }

    @Test
    fun launchingAnAppAlreadyOpenOnTheMainDisplayIsolatesTheHiddenTask() = withController { controller, _, _ ->
        val mainTask = ActivityManager.RunningTaskInfo().apply {
            taskId = 10
            topActivity = component
            javaClass.getField("displayId").setInt(this, 0)
        }
        app.currentTasks = listOf(mainTask)
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertTrue(app.launchIntents.single().flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0)
        assertEquals(41, first.taskId)
        app.currentTasks = listOf(mainTask) + app.currentTasks
        controller.releaseOwner("first")
        val second = controller.launchChecked("second", launchSpec()).assertSuccess()
        assertEquals(41, second.taskId)
        assertEquals(1, app.launchIntents.size)
        assertEquals(listOf(41), app.movedTaskIds)
    }

    @Test
    fun expiringADisplayRemovesItsTasksWithoutRemovingTakenOverTasks() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.releaseOwner("first")
        advanceBy(60_000)
        assertEquals(listOf(first.taskId), app.removedTaskIds)

        app.removedTaskIds.clear()
        val second = controller.launchChecked("second", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        controller.monitor()
        assertTrue(app.removedTaskIds.isEmpty())
    }

    @Test
    fun anotherOwnerCannotStealAnActiveDisplay() = withController { controller, _, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals("busy", controller.launchChecked("second", launchSpec()).assertFailure().code)
        assertEquals(first.geometry.displayId, controller.describeOwner("first", first.generation, true).assertSuccess().geometry.displayId)
        assertEquals(1, app.launchIntents.size)
        assertNotNull(displayManager.getDisplay(first.geometry.displayId))
    }

    @Test
    fun anIdleDisplayCanBeReusedWithoutBeingDestroyedByItsOldExpiry() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        val displayId = first.geometry.displayId
        controller.releaseOwner("first")
        controller.describeOwner("first", null, true).assertFailure()
        advanceBy(30_000)
        val second = controller.launchChecked("second", launchSpec()).assertSuccess()
        assertEquals(displayId, second.geometry.displayId)
        advanceBy(30_000)
        assertNotNull(displayManager.getDisplay(displayId))
        controller.releaseOwner("second")
        advanceBy(59_999)
        assertNotNull(displayManager.getDisplay(displayId))
        advanceBy(1)
        assertNull(displayManager.getDisplay(displayId))
    }

    @Test
    fun releasingAnUnknownOwnerKeepsTheActiveDisplay() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.releaseOwner("unknown")
        advanceBy(60_000)
        assertEquals(first.geometry.displayId, controller.describeOwner("first", first.generation, true).assertSuccess().geometry.displayId)
        assertNotNull(displayManager.getDisplay(first.geometry.displayId))
    }

    @Test
    fun closingTheControllerImmediatelyReleasesItsDisplay() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.releaseOwner("first")
        controller.close()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        advanceBy(60_000)
        controller.close()
        controller.describeOwner("first", null, true).assertFailure()
    }

    @Test
    fun movingTheAppToTheMainDisplayStopsControlAndNotifiesItsOwner() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        controller.monitor()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals(HiddenTakeoverEvent("first", first.generation), events.single())
    }

    @Test
    fun monitoringRecordsAdditionalTasksOnTheHiddenDisplay() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        val extra = ActivityManager.RunningTaskInfo().apply {
            taskId = 42
            javaClass.getField("displayId").setInt(this, first.geometry.displayId)
        }
        app.currentTasks = app.currentTasks + extra
        controller.monitor()
        assertTrue(events.isEmpty())
        extra.javaClass.getField("displayId").setInt(extra, 0)
        controller.monitor()
        assertEquals(HiddenTakeoverEvent("first", first.generation), events.single())
    }

    @Test
    fun losingAccessToTasksStopsControlAndReleasesTheDisplay() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.queryFailure = SecurityException("Task access revoked")
        controller.monitor()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals("first", events.single().owner)
    }

    @Test
    @Config(sdk = [37])
    fun nativeDisplayReleaseFailureStillStopsControlAndReportsTakeoverOnce() = withController { controller, _, events ->
        mockkConstructor(VirtualDisplay::class)
        every { anyConstructed<VirtualDisplay>().release() } answers {
            callOriginal()
            throw IllegalStateException("Display service failed after releasing the display")
        }
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        controller.monitor()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals("first", events.single().owner)
        controller.monitor()
        assertEquals(1, events.size)
    }

    @Test
    fun anExpiredDisplayIsRecreatedForTheNextOwner() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.releaseOwner("first")
        advanceBy(60_000)
        val second = controller.launchChecked("second", launchSpec()).assertSuccess()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        assertTrue(first.geometry.displayId != second.geometry.displayId)
        assertNotNull(displayManager.getDisplay(second.geometry.displayId))
    }

    @Test
    fun aLaunchReplacesATakenOverDisplayBeforeStartingTheNextApp() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        val replacement = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals(first.generation, events.single().generation)
        assertTrue(replacement.generation > events.single().generation)
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        assertTrue(first.geometry.displayId != replacement.geometry.displayId)
        assertEquals("first", events.single().owner)
    }

    @Test
    fun takeoverWithoutCollectorsStillReleasesTheDisplay() = withController { controller, _, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        controller.monitor()
        controller.describeOwner("first", null, true).assertFailure()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
    }

    @Test
    @Config(sdk = [37])
    fun failedInputOnAMovedTaskReportsTakeoverAndReleasesTheDisplay() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        ShadowDisplayManager.removeDisplay(first.geometry.displayId)
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        val reply = controller.resolveDisplayForInput("first", null, true, isTextInput = true).assertFailure()
        assertEquals("user_takeover", reply.code)
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals("first", events.single().owner)
    }

    @Test
    fun alwaysOnPreventsIdleExpiryUntilDisabledAndSurvivesReleaseCurrentOwner() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        val displayId = first.geometry.displayId
        controller.setAlwaysOn(true)
        controller.releaseOwner("first")
        advanceBy(120_000)
        assertNotNull(displayManager.getDisplay(displayId))

        val second = controller.launchChecked("second", launchSpec()).assertSuccess()
        assertEquals(displayId, second.geometry.displayId)
        controller.releaseCurrentOwner()
        advanceBy(120_000)
        assertNotNull(displayManager.getDisplay(displayId))

        controller.setAlwaysOn(false)
        advanceBy(59_999)
        assertNotNull(displayManager.getDisplay(displayId))
        advanceBy(1)
        assertNull(displayManager.getDisplay(displayId))
    }
}
