package com.zoffl.mybot

import android.Manifest
import android.app.UiAutomation
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test

class MainActivityReturnTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @After
    fun closeSessionService() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        context.stopService(Intent(context, SessionService::class.java))
        instrumentation.waitForIdleSync()
    }

    @Test
    fun returningFromChromeKeepsTheOpenChatAndBrowser() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        automation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        fun activities(): String = ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("dumpsys activity activities")
        ).bufferedReader().use { it.readText() }
        val chromeRecord = Regex("(?m)^\\s*\\* Hist[^\\n]*ActivityRecord\\{([^\\s]+)[^\\n]*com\\.android\\.chrome/")
        val resumedChrome = Regex("(?:topResumedActivity|mResumedActivity)[^\\n]*com\\.android\\.chrome/org\\.chromium\\.chrome\\.browser\\.ChromeTabbedActivity")
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { scenario ->
            lateinit var original: MainActivity
            scenario.onActivity { original = it }
            compose.waitUntil(20_000) {
                compose.onAllNodes(hasContentDescription("Menu") and isEnabled())
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription("Menu").performClick()
            compose.onNodeWithText("Chat").performClick()
            compose.waitUntil(20_000) { compose.onAllNodes(hasSetTextAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasSetTextAction()).performTextInput("Keep this draft after searching codex")
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=codex"))
                .setPackage("com.android.chrome")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            compose.waitUntil(10_000) { resumedChrome.containsMatchIn(activities()) }
            val chromeActivities = chromeRecord.findAll(activities()).map { it.groupValues[1] }.toSet()
            assertTrue("Chrome must be open before returning to MyBot.", chromeActivities.isNotEmpty())
            repeat(2) {
                val launchOutput = ParcelFileDescriptor.AutoCloseInputStream(
                    automation.executeShellCommand(
                        "am start -W -a android.intent.action.MAIN -n ${context.packageName}/${MainActivity::class.java.name} -f 0x10000000"
                    )
                ).bufferedReader().use { it.readText() }
                assertTrue("Returning to MyBot must launch successfully. $launchOutput", launchOutput.contains("Status: ok"))
                var resumed: MainActivity? = null
                compose.waitUntil(10_000) {
                    instrumentation.runOnMainSync {
                        resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                            .filterIsInstance<MainActivity>().singleOrNull()
                    }
                    resumed != null
                }
                assertSame("Returning must reuse the existing MyBot activity.", original, resumed)
                compose.onNodeWithText("Chat").assertIsDisplayed()
                compose.onNode(hasSetTextAction()).assertTextEquals("Keep this draft after searching codex")
                val remainingChromeActivities = chromeRecord.findAll(activities()).map { it.groupValues[1] }.toSet()
                assertTrue("Returning must keep Chrome open.", remainingChromeActivities.containsAll(chromeActivities))
            }
        }
    }
}
