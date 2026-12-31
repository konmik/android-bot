package com.zoffl.android.bot.device

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.HiddenTaskSelection
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.IntentExtraValue
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.ResolvedLaunchActivity
import com.zoffl.android.bot.gateway.device.RunningTaskSummary
import com.zoffl.android.bot.gateway.device.selectHiddenLaunchTarget
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34, 35, 37], application = HiddenDisplayNativeApplication::class)
class HiddenLaunchPlanTest {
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
    private val secondActivity = ComponentName("com.example.hidden", "com.example.hidden.SettingsActivity")
    private val launcherAlias = ComponentName("com.example.hidden", "com.example.hidden.LauncherAlias")

    @Before
    fun registerTestActivities() {
        setupHiddenDisplayApp(app, component)
        val pm = shadowOf(app.packageManager)
        val mainLauncher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(component.packageName)
        pm.addResolveInfoForIntent(mainLauncher, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = launcherAlias.packageName; name = launcherAlias.className }
        })
        pm.addResolveInfoForIntent(Intent(Intent.ACTION_VIEW).setComponent(secondActivity), ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = secondActivity.packageName; name = secondActivity.className }
        })
        pm.addResolveInfoForIntent(Intent(Intent.ACTION_MAIN).setComponent(component).putExtra("k", "v"), ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = component.packageName; name = component.className }
        })
    }

    private fun withSession(
        block: suspend TestScope.(HiddenDisplaySession, (Long) -> Unit, MutableList<HiddenTakeoverEvent>) -> Unit,
    ) = withHiddenDisplaySession(app, component) { session, _, advanceBy, events ->
        block(session, advanceBy, events)
    }

    private fun resolvedFor(
        target: ComponentName = component,
        replacesTask: Boolean = false,
        isLauncher: Boolean = false,
    ) = ResolvedLaunchActivity(target, target.packageName, replacesTask, isLauncher, "intent:#Intent;end", "intent:#Intent;end")

    @Test
    fun selectionDistinguishesPlainReopenPayloadReplacementAndOtherDisplayIsolation() {
        val spec = IntentLaunchSpec(action = Intent.ACTION_MAIN, component = component.flattenToString())
        val resolved = resolvedFor()

        val fresh = selectHiddenLaunchTarget(emptyList(), emptyMap(), 2, spec, resolved)
        assertEquals(HiddenTaskSelection(null, null, false, component.packageName, false), fresh)

        val onMainOnly = listOf(RunningTaskSummary(10, 0, component))
        val mainAffinities = mapOf(10 to component.packageName)
        val isolated = selectHiddenLaunchTarget(onMainOnly, mainAffinities, 2, spec, resolved)
        assertEquals(HiddenTaskSelection(null, null, true, component.packageName, false), isolated)

        val onHiddenTop = listOf(RunningTaskSummary(41, 2, component))
        val hiddenAffinities = mapOf(41 to component.packageName)
        assertEquals(
            HiddenTaskSelection(41, null, false, component.packageName, true),
            selectHiddenLaunchTarget(onHiddenTop, hiddenAffinities, 2, spec, resolved),
        )

        val behindOther = listOf(
            RunningTaskSummary(99, 2, ComponentName("com.other", "com.other.Main")),
            RunningTaskSummary(41, 2, ComponentName(component.packageName, "com.example.hidden.GameActivity"), baseActivity = component),
        )
        val behindAffinities = mapOf(99 to "com.other", 41 to component.packageName)
        assertEquals(
            HiddenTaskSelection(41, null, false, component.packageName, false),
            selectHiddenLaunchTarget(behindOther, behindAffinities, 2, spec, resolved),
        )

        val trampoline = listOf(
            RunningTaskSummary(41, 2, ComponentName(component.packageName, "com.example.hidden.TabbedActivity"), origActivity = launcherAlias),
        )
        assertEquals(
            HiddenTaskSelection(41, null, false, component.packageName, true),
            selectHiddenLaunchTarget(trampoline, hiddenAffinities, 2, spec, resolvedFor(launcherAlias, isLauncher = true)),
        )

        val payloadSpec = IntentLaunchSpec(
            action = Intent.ACTION_MAIN,
            component = component.flattenToString(),
            extras = mapOf("k" to IntentExtraValue.Text("v")),
        )
        val onBoth = onMainOnly + onHiddenTop
        val bothAffinities = mainAffinities + hiddenAffinities
        assertEquals(
            HiddenTaskSelection(null, 41, false, component.packageName, true),
            selectHiddenLaunchTarget(onBoth, bothAffinities, 2, payloadSpec, resolved),
        )

        assertEquals(
            HiddenTaskSelection(null, null, false, component.packageName, true),
            selectHiddenLaunchTarget(onHiddenTop, hiddenAffinities, 2, payloadSpec, resolved),
        )

        val subActivitySpec = IntentLaunchSpec(component = secondActivity.flattenToString())
        assertEquals(
            HiddenTaskSelection(null, null, false, component.packageName, false),
            selectHiddenLaunchTarget(onHiddenTop, hiddenAffinities, 2, subActivitySpec, resolvedFor(secondActivity)),
        )

        val customActionSpec = IntentLaunchSpec(action = "com.example.CUSTOM", component = component.flattenToString())
        assertEquals(
            HiddenTaskSelection(null, null, false, component.packageName, true),
            selectHiddenLaunchTarget(onHiddenTop, hiddenAffinities, 2, customActionSpec, resolved),
        )

        assertEquals(
            HiddenTaskSelection(null, null, true, component.packageName, false),
            selectHiddenLaunchTarget(onBoth, bothAffinities, 2, spec, resolvedFor(replacesTask = true)),
        )
    }

    @Test
    fun payloadLaunchTargetsExistingHiddenTaskWhenMainDisplayAlsoRunsTheApp() = withSession { session, _, _ ->
        val first = session.launchOnVirtualDisplay("first", hiddenDisplayLaunchSpec(component)).assertSuccess()
        val mainTask = ActivityManager.RunningTaskInfo().apply {
            taskId = 10
            topActivity = component
            javaClass.getField("displayId").setInt(this, 0)
        }
        app.currentTasks = listOf(mainTask) + app.currentTasks
        val payloadSpec = IntentLaunchSpec(
            action = Intent.ACTION_MAIN,
            component = component.flattenToString(),
            extras = mapOf("k" to IntentExtraValue.Text("v")),
        )
        val second = session.launchOnVirtualDisplay("first", payloadSpec).assertSuccess()
        assertEquals(first.taskId, second.taskId)
        assertEquals(1, app.startedInTaskIntents.size)
        assertEquals(41, app.startedInTaskIntents.single().second)
        assertEquals(0, app.startedInTaskIntents.single().first.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    }

    @Test
    fun moveTaskAndRemoveTaskFailuresAreReportedCleanly() = withSession { session, _, _ ->
        session.launchOnVirtualDisplay("first", hiddenDisplayLaunchSpec(component)).assertSuccess()
        app.moveTaskFailure = SecurityException("Reorder denied")
        val failure = session.launchOnVirtualDisplay("first", hiddenDisplayLaunchSpec(component)).assertFailure()
        assertEquals("hidden_launch_failed", failure.code)
        assertEquals("Reorder denied", failure.message)

        app.moveTaskFailure = null
        app.removeTaskFailure = SecurityException("Remove denied")
        session.close()
        assertTrue(app.removedTaskIds.isEmpty())
    }

    @Test
    fun hiddenTasksReportsStartActivityAndRemovesDisplayTasks() = runTest {
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val tasks = HiddenTasks(app, mockk<HiddenShell>(relaxed = true), dispatchers).also { it.initialize().assertSuccess() }
        val spec = IntentLaunchSpec(action = Intent.ACTION_MAIN, component = component.flattenToString())
        app.startActivityResult = -91
        val rejected = tasks.startActivity(spec, 2, 41).assertFailure()
        assertEquals("intent_failed", rejected.code)

        app.startActivityResult = 0
        tasks.startActivity(spec, 2, 41).assertSuccess()
        app.currentTasks = listOf(
            ActivityManager.RunningTaskInfo().apply {
                taskId = 10
                topActivity = component
                javaClass.getField("displayId").setInt(this, 0)
            },
            ActivityManager.RunningTaskInfo().apply {
                taskId = 41
                topActivity = component
                javaClass.getField("displayId").setInt(this, 2)
            },
        )
        tasks.removeTasksOnDisplay(2).assertSuccess()
        assertEquals(listOf(41), app.removedTaskIds)

        app.removeTaskFailure = IllegalStateException("Task gone")
        app.currentTasks = listOf(
            ActivityManager.RunningTaskInfo().apply {
                taskId = 42
                topActivity = component
                javaClass.getField("displayId").setInt(this, 2)
            },
        )
        assertEquals("adb_failed", tasks.removeTasksOnDisplay(2).assertFailure().code)
        assertEquals(listOf(41), app.removedTaskIds)
        assertFalse(app.startedInTaskIntents.isEmpty())
        assertNull(app.launchError)
    }
}
