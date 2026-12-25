package com.zoffl.android.bot.device

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import com.zoffl.android.bot.gateway.device.HiddenDisplayController
import com.zoffl.android.bot.gateway.device.HiddenLaunchPlan
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.IntentExtraValue
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.RunningTaskSummary
import com.zoffl.android.bot.gateway.device.planHiddenLaunch
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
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

    private fun withController(
        block: suspend TestScope.(HiddenDisplayController, (Long) -> Unit, MutableList<HiddenTakeoverEvent>) -> Unit,
    ) = withHiddenDisplayController(app, component, block)

    @Test
    fun planDistinguishesPlainReopenPayloadReplacementAndOtherDisplayIsolation() {
        val intent = Intent(Intent.ACTION_MAIN).setComponent(component)
        val spec = IntentLaunchSpec(action = Intent.ACTION_MAIN, component = component.flattenToString())

        val fresh = planHiddenLaunch(app, emptyList(), 2, spec, intent, component)
        assertEquals(HiddenLaunchPlan.StartActivity(createSeparateTask = false, targetAffinity = component.packageName, alreadyTop = false), fresh)

        val onMainOnly = listOf(RunningTaskSummary(10, 0, component))
        val isolated = planHiddenLaunch(app, onMainOnly, 2, spec, intent, component)
        assertEquals(HiddenLaunchPlan.StartActivity(createSeparateTask = true, targetAffinity = component.packageName, alreadyTop = false), isolated)

        val onHiddenTop = listOf(RunningTaskSummary(41, 2, component))
        assertEquals(HiddenLaunchPlan.BringToFront(41, alreadyTop = true), planHiddenLaunch(app, onHiddenTop, 2, spec, intent, component))

        val behindOther = listOf(
            RunningTaskSummary(99, 2, ComponentName("com.other", "com.other.Main")),
            RunningTaskSummary(41, 2, ComponentName(component.packageName, "com.example.hidden.GameActivity"), baseActivity = component),
        )
        assertEquals(HiddenLaunchPlan.BringToFront(41, alreadyTop = false), planHiddenLaunch(app, behindOther, 2, spec, intent, component))

        val trampoline = listOf(
            RunningTaskSummary(41, 2, ComponentName(component.packageName, "com.example.hidden.TabbedActivity"), origActivity = launcherAlias),
        )
        assertEquals(HiddenLaunchPlan.BringToFront(41, alreadyTop = true), planHiddenLaunch(app, trampoline, 2, spec, intent, launcherAlias))

        val payloadSpec = IntentLaunchSpec(
            action = Intent.ACTION_MAIN,
            component = component.flattenToString(),
            extras = mapOf("k" to IntentExtraValue.Text("v")),
        )
        val onBoth = onMainOnly + onHiddenTop
        val payloadWithMain = planHiddenLaunch(app, onBoth, 2, payloadSpec, intent, component)
        assertEquals(HiddenLaunchPlan.StartInTask(41, alreadyTop = true), payloadWithMain)

        val payloadHiddenOnly = planHiddenLaunch(app, onHiddenTop, 2, payloadSpec, intent, component)
        assertEquals(HiddenLaunchPlan.StartActivity(createSeparateTask = false, targetAffinity = component.packageName, alreadyTop = true), payloadHiddenOnly)

        val subActivitySpec = IntentLaunchSpec(component = secondActivity.flattenToString())
        val subActivityPlan = planHiddenLaunch(app, onHiddenTop, 2, subActivitySpec, Intent(Intent.ACTION_VIEW).setComponent(secondActivity), secondActivity)
        assertEquals(HiddenLaunchPlan.StartActivity(createSeparateTask = false, targetAffinity = component.packageName, alreadyTop = false), subActivityPlan)

        val customActionSpec = IntentLaunchSpec(action = "com.example.CUSTOM", component = component.flattenToString())
        val customActionPlan = planHiddenLaunch(app, onHiddenTop, 2, customActionSpec, Intent("com.example.CUSTOM").setComponent(component), component)
        assertEquals(HiddenLaunchPlan.StartActivity(createSeparateTask = false, targetAffinity = component.packageName, alreadyTop = true), customActionPlan)

        val replacingIntent = Intent(Intent.ACTION_MAIN).setComponent(component).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val replacingPlan = planHiddenLaunch(app, onBoth, 2, spec, replacingIntent, component)
        assertEquals(HiddenLaunchPlan.StartActivity(createSeparateTask = true, targetAffinity = component.packageName, alreadyTop = false), replacingPlan)
    }

    @Test
    fun payloadLaunchTargetsExistingHiddenTaskWhenMainDisplayAlsoRunsTheApp() = withController { controller, _, _ ->
        val first = controller.launchChecked("first", hiddenDisplayLaunchSpec(component)).assertSuccess()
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
        val second = controller.launchChecked("first", payloadSpec).assertSuccess()
        assertEquals(first.taskId, second.taskId)
        assertEquals(1, app.startedInTaskIntents.size)
        assertEquals(41, app.startedInTaskIntents.single().second)
        assertEquals(0, app.startedInTaskIntents.single().first.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    }

    @Test
    fun moveTaskAndRemoveTaskFailuresAreReportedCleanly() = withController { controller, _, _ ->
        controller.launchChecked("first", hiddenDisplayLaunchSpec(component)).assertSuccess()
        app.moveTaskFailure = SecurityException("Reorder denied")
        val failure = controller.launchChecked("first", hiddenDisplayLaunchSpec(component)).assertFailure()
        assertEquals("hidden_launch_failed", failure.code)
        assertEquals("Reorder denied", failure.message)

        app.moveTaskFailure = null
        app.removeTaskFailure = SecurityException("Remove denied")
        controller.destroyPool()
        assertTrue(app.removedTaskIds.isEmpty())
    }

    @Test
    fun hiddenTasksReportsStartActivityAndRemovesDisplayTasks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tasks = HiddenTasks.create(dispatcher).assertSuccess()
        app.startActivityResult = -91
        val rejected = tasks.startActivityInTask(Intent(Intent.ACTION_MAIN).setComponent(component), 2, 41).assertFailure()
        assertEquals("intent_failed", rejected.code)

        app.startActivityResult = 0
        tasks.startActivityInTask(Intent(Intent.ACTION_MAIN).setComponent(component), 2, 41).assertSuccess()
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
        tasks.removeTasksOnDisplay(2)
        assertEquals(listOf(41), app.removedTaskIds)

        app.removeTaskFailure = IllegalStateException("Task gone")
        app.currentTasks = listOf(
            ActivityManager.RunningTaskInfo().apply {
                taskId = 42
                topActivity = component
                javaClass.getField("displayId").setInt(this, 2)
            },
        )
        tasks.removeTasksOnDisplay(2)
        assertEquals(listOf(41), app.removedTaskIds)
        assertFalse(app.startedInTaskIntents.isEmpty())
        assertNull(app.launchError)
    }
}
