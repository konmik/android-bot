package com.zoffl.android.bot.device

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import io.mockk.every
import io.mockk.mockkConstructor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun withSession(
        block: suspend TestScope.(HiddenDisplaySession, (Long) -> Unit, MutableList<HiddenTakeoverEvent>) -> Unit,
    ) = withHiddenDisplaySession(app, component) { session, _, advanceBy, events ->
        block(session, advanceBy, events)
    }

    @Test
    fun aLaunchOwnsARealDisplayAndSelectsItsAppTask() = withSession { session, _, _ ->
        val result = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertTrue(result.hidden)
        val described = session.describeDisplay("first", null, true).assertSuccess()
        assertEquals(result.geometry.displayId, described.geometry.displayId)
        assertEquals(41, result.taskId)
        assertNotNull(displayManager.getDisplay(result.geometry.displayId))
        session.describeDisplay("second", null, true).assertFailure()
    }

    @Test
    fun theSameOwnerReusesItsDisplayAndContinuesTheExistingTask() = withSession { session, _, _ ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertEquals(first.geometry.displayId, session.describeDisplay("first", first.generation, true).assertSuccess().geometry.displayId)
        val next = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertTrue(next.generation > first.generation)
        session.describeDisplay("first", first.generation, true).assertFailure()
        assertEquals(first.geometry.displayId, session.describeDisplay("first", next.generation, true).assertSuccess().geometry.displayId)
        assertEquals(first.geometry.displayId, session.describeDisplay("first", null, true).assertSuccess().geometry.displayId)
        assertEquals(1, app.launchIntents.size)
        assertEquals(0, app.launchIntents.first().flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        assertEquals(listOf(41), app.movedTaskIds)
    }

    @Test
    fun sequentialOwnersReuseExistingHiddenTaskWithoutCreatingDuplicates() = withSession { session, _, _ ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        session.releaseOwner("first")
        val second = session.launchOnVirtualDisplay("second", launchSpec()).assertSuccess()
        assertEquals(first.geometry.displayId, second.geometry.displayId)
        assertEquals(first.taskId, second.taskId)
        assertEquals(1, app.launchIntents.size)
        assertEquals(listOf(41), app.movedTaskIds)
    }

    @Test
    fun launchingAnAppAlreadyOpenOnTheMainDisplayIsolatesTheHiddenTask() = withSession { session, _, _ ->
        val mainTask = ActivityManager.RunningTaskInfo().apply {
            taskId = 10
            topActivity = component
            javaClass.getField("displayId").setInt(this, 0)
        }
        app.currentTasks = listOf(mainTask)
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertTrue(app.launchIntents.single().flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0)
        assertEquals(41, first.taskId)
        app.currentTasks = listOf(mainTask) + app.currentTasks
        session.releaseOwner("first")
        val second = session.launchOnVirtualDisplay("second", launchSpec()).assertSuccess()
        assertEquals(41, second.taskId)
        assertEquals(1, app.launchIntents.size)
        assertEquals(listOf(41), app.movedTaskIds)
    }

    @Test
    fun expiringADisplayRemovesItsTasksWithoutRemovingTakenOverTasks() = withSession { session, advanceBy, _ ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        session.releaseOwner("first")
        advanceBy(60_000)
        assertEquals(listOf(first.taskId), app.removedTaskIds)

        app.removedTaskIds.clear()
        session.launchOnVirtualDisplay("second", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        session.reconcileDisplayTasks()
        assertTrue(app.removedTaskIds.isEmpty())
    }

    @Test
    fun anotherOwnerCannotStealAnActiveDisplay() = withSession { session, _, _ ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertEquals("busy", session.launchOnVirtualDisplay("second", launchSpec()).assertFailure().code)
        assertEquals(first.geometry.displayId, session.describeDisplay("first", first.generation, true).assertSuccess().geometry.displayId)
        assertEquals(1, app.launchIntents.size)
        assertNotNull(displayManager.getDisplay(first.geometry.displayId))
    }

    @Test
    fun anIdleDisplayCanBeReusedWithoutBeingDestroyedByItsOldExpiry() = withSession { session, advanceBy, _ ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        val displayId = first.geometry.displayId
        session.releaseOwner("first")
        session.describeDisplay("first", null, true).assertFailure()
        advanceBy(30_000)
        val second = session.launchOnVirtualDisplay("second", launchSpec()).assertSuccess()
        assertEquals(displayId, second.geometry.displayId)
        advanceBy(30_000)
        assertNotNull(displayManager.getDisplay(displayId))
        session.releaseOwner("second")
        advanceBy(59_999)
        assertNotNull(displayManager.getDisplay(displayId))
        advanceBy(1)
        assertNull(displayManager.getDisplay(displayId))
    }

    @Test
    fun releasingAnUnknownOwnerKeepsTheActiveDisplay() = withSession { session, advanceBy, _ ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        session.releaseOwner("unknown")
        advanceBy(60_000)
        assertEquals(first.geometry.displayId, session.describeDisplay("first", first.generation, true).assertSuccess().geometry.displayId)
        assertNotNull(displayManager.getDisplay(first.geometry.displayId))
    }

    @Test
    fun closingTheSessionImmediatelyReleasesItsDisplayAndRejectsFurtherOperations() =
        withHiddenDisplaySession(app, component) { session, preview, advanceBy, _ ->
            val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
            session.releaseOwner("first")
            session.close()
            assertTrue(session.state.value.closed)
            assertNull(displayManager.getDisplay(first.geometry.displayId))
            advanceBy(60_000)
            session.close()
            session.describeDisplay("first", null, true).assertFailure()
            session.launchOnVirtualDisplay("second", launchSpec()).assertFailure()
            session.captureDisplay("first", null, true).assertFailure()
            session.resolveDisplayForInput("first", null, true).assertFailure()
            session.verifyDisplayOwnership("first", null, true).assertFailure()
            preview.setEnabled(true, "com.example").assertFailure()
            preview.close()
            preview.setEnabled(true, "com.example").assertFailure()
        }

    @Test
    fun movingTheAppToTheMainDisplayStopsControlAndNotifiesItsOwner() = withSession { session, _, events ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        session.reconcileDisplayTasks()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        session.describeDisplay("first", null, true).assertFailure()
        assertEquals(HiddenTakeoverEvent("first", first.generation), events.single())
    }

    @Test
    fun monitoringRecordsAdditionalTasksOnTheHiddenDisplay() = withSession { session, _, events ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        val extra = ActivityManager.RunningTaskInfo().apply {
            taskId = 42
            javaClass.getField("displayId").setInt(this, first.geometry.displayId)
        }
        app.currentTasks = app.currentTasks + extra
        session.reconcileDisplayTasks()
        assertTrue(events.isEmpty())
        extra.javaClass.getField("displayId").setInt(extra, 0)
        session.reconcileDisplayTasks()
        assertEquals(HiddenTakeoverEvent("first", first.generation), events.single())
    }

    @Test
    fun losingAccessToTasksStopsControlAndReleasesTheDisplay() = withSession { session, _, events ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        app.queryFailure = SecurityException("Task access revoked")
        session.reconcileDisplayTasks()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        session.describeDisplay("first", null, true).assertFailure()
        assertEquals("first", events.single().owner)
    }

    @Test
    @Config(sdk = [37])
    fun nativeDisplayReleaseFailureStillStopsControlAndReportsTakeoverOnce() = withSession { session, _, events ->
        mockkConstructor(VirtualDisplay::class)
        every { anyConstructed<VirtualDisplay>().release() } answers {
            callOriginal()
            throw IllegalStateException("Display service failed after releasing the display")
        }
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        session.reconcileDisplayTasks()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        session.describeDisplay("first", null, true).assertFailure()
        assertEquals("first", events.single().owner)
        session.reconcileDisplayTasks()
        assertEquals(1, events.size)
    }

    @Test
    fun anExpiredDisplayIsRecreatedForTheNextOwner() = withSession { session, advanceBy, _ ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        session.releaseOwner("first")
        advanceBy(60_000)
        val second = session.launchOnVirtualDisplay("second", launchSpec()).assertSuccess()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        assertTrue(first.geometry.displayId != second.geometry.displayId)
        assertNotNull(displayManager.getDisplay(second.geometry.displayId))
    }

    @Test
    fun aLaunchReplacesATakenOverDisplayBeforeStartingTheNextApp() = withSession { session, _, events ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        val replacement = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertEquals(first.generation, events.single().generation)
        assertTrue(replacement.generation > events.single().generation)
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        assertTrue(first.geometry.displayId != replacement.geometry.displayId)
        assertEquals("first", events.single().owner)
    }

    @Test
    fun takeoverWithoutCollectorsStillReleasesTheDisplay() = withSession { session, _, _ ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        session.reconcileDisplayTasks()
        session.describeDisplay("first", null, true).assertFailure()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
    }

    @Test
    @Config(sdk = [37])
    fun failedInputOnAMovedTaskReportsTakeoverAndReleasesTheDisplay() = withSession { session, _, events ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        ShadowDisplayManager.removeDisplay(first.geometry.displayId)
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        val reply = session.resolveDisplayForInput("first", null, true).assertFailure()
        assertEquals("user_takeover", reply.code)
        session.describeDisplay("first", null, true).assertFailure()
        assertEquals("first", events.single().owner)
    }

    @Test
    fun alwaysOnPreventsIdleExpiryUntilDisabledAndSurvivesReleaseCurrentOwner() = withSession { session, advanceBy, _ ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        val displayId = first.geometry.displayId
        assertFalse(session.state.value.alwaysOn)
        session.setAlwaysOn(true)
        assertTrue(session.state.value.alwaysOn)
        session.releaseOwner("first")
        advanceBy(120_000)
        assertNotNull(displayManager.getDisplay(displayId))

        val second = session.launchOnVirtualDisplay("second", launchSpec()).assertSuccess()
        assertEquals(displayId, second.geometry.displayId)
        session.releaseCurrentOwner()
        advanceBy(120_000)
        assertNotNull(displayManager.getDisplay(displayId))

        session.setAlwaysOn(false)
        assertFalse(session.state.value.alwaysOn)
        advanceBy(59_999)
        assertNotNull(displayManager.getDisplay(displayId))
        advanceBy(1)
        assertNull(displayManager.getDisplay(displayId))
    }

    @Test
    fun newTakeoverCollectorDoesNotReceiveStaleEventsFromBeforeSubscription() = withSession { session, _, events ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        session.reconcileDisplayTasks()
        assertEquals(listOf(HiddenTakeoverEvent("first", first.generation)), events)

        val lateEvents = mutableListOf<HiddenTakeoverEvent>()
        val lateCollector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            session.takeovers.collect { lateEvents += it }
        }
        try {
            assertTrue(lateEvents.isEmpty())
        } finally {
            lateCollector.cancel()
        }
    }
}
