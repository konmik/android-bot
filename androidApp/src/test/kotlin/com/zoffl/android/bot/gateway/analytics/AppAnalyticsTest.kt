package com.zoffl.android.bot.gateway.analytics

import android.app.Application
import android.content.Context
import android.os.Bundle
import com.google.firebase.FirebaseApp
import com.google.firebase.analytics.FirebaseAnalytics
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppAnalyticsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        mockkStatic(FirebaseApp::class)
        mockkStatic(FirebaseAnalytics::class)
    }

    @After
    fun tearDown() {
        unmockkStatic(FirebaseApp::class, FirebaseAnalytics::class)
    }

    private fun initializedFirebase(): FirebaseAnalytics {
        val firebase = mockk<FirebaseAnalytics>(relaxed = true)
        every { FirebaseApp.getApps(context) } returns listOf(mockk())
        every { FirebaseAnalytics.getInstance(context) } returns firebase
        return firebase
    }

    private fun bundleMap(bundle: Bundle?): Map<String, String?> {
        if (bundle == null) return emptyMap()
        return bundle.keySet().associateWith { bundle.getString(it) }
    }

    @Test
    fun logsAllScheduledTaskEventsWithExpectedParameters() = runTest {
        val firebase = initializedFirebase()
        val analytics = AppAnalytics(context, mockDispatchers())
        val names = mutableListOf<String>()
        val bundles = mutableListOf<Bundle?>()
        every { firebase.logEvent(capture(names), captureNullable(bundles)) } returns Unit

        val once = TaskSchedule.At("2026-01-01T00:00:00Z")
        val cron = TaskSchedule.Cron("* * * * *", "UTC")
        val pi = TaskAction.Pi("Check")
        val shell = TaskAction.Shell("echo ok")
        val intent = TaskAction.AndroidIntent(IntentLaunchSpec(action = "android.settings.SETTINGS"))

        analytics.logScheduledTaskCreated(once, pi).assertSuccess()
        analytics.logScheduledTaskCreated(cron, shell).assertSuccess()
        analytics.logScheduledTaskCreated(once, intent).assertSuccess()
        analytics.logScheduledTaskFinished(pi, "completed").assertSuccess()
        analytics.logScheduledTaskFinished(shell, "  FAILED / Timed Out! ").assertSuccess()
        analytics.logScheduledTaskFinished(intent, "   ").assertSuccess()
        analytics.logScheduledTaskCancelled().assertSuccess()
        analytics.logScheduledTaskDeleted().assertSuccess()

        assertEquals(
            listOf(
                "scheduled_task_created" to mapOf("schedule_kind" to "once", "action_kind" to "pi"),
                "scheduled_task_created" to mapOf("schedule_kind" to "cron", "action_kind" to "shell"),
                "scheduled_task_created" to mapOf("schedule_kind" to "once", "action_kind" to "intent"),
                "scheduled_task_finished" to mapOf("action_kind" to "pi", "status" to "completed"),
                "scheduled_task_finished" to mapOf("action_kind" to "shell", "status" to "failed___timed_out_"),
                "scheduled_task_finished" to mapOf("action_kind" to "intent"),
                "scheduled_task_cancelled" to emptyMap(),
                "scheduled_task_deleted" to emptyMap(),
            ),
            names.zip(bundles.map(::bundleMap)),
        )
        assertNull(bundles[6])
        assertNull(bundles[7])
    }

    @Test
    fun logsAllBotChatBackupAndVoiceEventsWithExpectedParameters() = runTest {
        val firebase = initializedFirebase()
        val analytics = AppAnalytics(context, mockDispatchers())
        val names = mutableListOf<String>()
        val bundles = mutableListOf<Bundle?>()
        every { firebase.logEvent(capture(names), captureNullable(bundles)) } returns Unit

        analytics.logBotCreated().assertSuccess()
        analytics.logBotDeleted().assertSuccess()
        analytics.logChatMessageSent(isOpenChat = true, hasAttachments = false).assertSuccess()
        analytics.logChatMessageSent(isOpenChat = true, hasAttachments = true).assertSuccess()
        analytics.logChatMessageSent(isOpenChat = false, hasAttachments = false).assertSuccess()
        analytics.logChatMessageSent(isOpenChat = false, hasAttachments = true).assertSuccess()
        analytics.logBackupFinished(succeeded = true).assertSuccess()
        analytics.logBackupFinished(succeeded = false).assertSuccess()
        analytics.logVoiceDictationCompleted().assertSuccess()

        assertEquals(
            listOf(
                "bot_created" to emptyMap(),
                "bot_deleted" to emptyMap(),
                "chat_message_sent" to mapOf("origin" to "open_chat", "has_attachments" to "false"),
                "chat_message_sent" to mapOf("origin" to "open_chat", "has_attachments" to "true"),
                "chat_message_sent" to mapOf("origin" to "bot", "has_attachments" to "false"),
                "chat_message_sent" to mapOf("origin" to "bot", "has_attachments" to "true"),
                "backup_finished" to mapOf("succeeded" to "true"),
                "backup_finished" to mapOf("succeeded" to "false"),
                "voice_dictation_completed" to emptyMap(),
            ),
            names.zip(bundles.map(::bundleMap)),
        )
        assertNull(bundles[0])
        assertNull(bundles[1])
        assertNull(bundles[8])
    }

    @Test
    fun logsAllSetupEventsWithNormalizedAndSanitizedDetails() = runTest {
        val firebase = initializedFirebase()
        val analytics = AppAnalytics(context, mockDispatchers())
        val names = mutableListOf<String>()
        val bundles = mutableListOf<Bundle?>()
        every { firebase.logEvent(capture(names), captureNullable(bundles)) } returns Unit

        val longEngineId = "A".repeat(45) + "-tail"

        analytics.logSetupCompleted().assertSuccess()
        analytics.logProviderAuthCompleted(" OAuth ").assertSuccess()
        analytics.logProviderAuthCompleted("API_KEY").assertSuccess()
        analytics.logProviderAuthCompleted("custom_sso").assertSuccess()
        analytics.logDefaultModelSelected().assertSuccess()
        analytics.logDeviceControlConnected().assertSuccess()
        analytics.logWebSearchConfigured("  BRAVE API/v2!  ").assertSuccess()
        analytics.logWebSearchConfigured("   \t\n  ").assertSuccess()
        analytics.logWebSearchConfigured(longEngineId).assertSuccess()
        analytics.logScreenCredentialSaved(CredentialKind.Pin).assertSuccess()
        analytics.logScreenCredentialSaved(CredentialKind.Password).assertSuccess()
        analytics.logScreenCredentialSaved(CredentialKind.None).assertSuccess()

        assertEquals(
            listOf(
                "setup_completed" to emptyMap(),
                "setup_step_completed" to mapOf("step" to "provider_auth", "detail" to "oauth"),
                "setup_step_completed" to mapOf("step" to "provider_auth", "detail" to "api_key"),
                "setup_step_completed" to mapOf("step" to "provider_auth", "detail" to "other"),
                "setup_step_completed" to mapOf("step" to "default_model"),
                "setup_step_completed" to mapOf("step" to "device_control"),
                "setup_step_completed" to mapOf("step" to "web_search", "detail" to "brave_api_v2_"),
                "setup_step_completed" to mapOf("step" to "web_search"),
                "setup_step_completed" to mapOf("step" to "web_search", "detail" to "a".repeat(40)),
                "setup_step_completed" to mapOf("step" to "screen_credential", "detail" to "pin"),
                "setup_step_completed" to mapOf("step" to "screen_credential", "detail" to "password"),
                "setup_step_completed" to mapOf("step" to "screen_credential", "detail" to "none"),
            ),
            names.zip(bundles.map(::bundleMap)),
        )
        assertNull(bundles[0])
    }

    @Test
    fun returnsFailureWhenFirebaseAppIsNotInitialized() = runTest {
        every { FirebaseApp.getApps(context) } returns emptyList()
        val analytics = AppAnalytics(context, mockDispatchers())

        assertEquals("Firebase is not initialized.", analytics.logBotCreated().assertFailure())
        verify(exactly = 0) { FirebaseAnalytics.getInstance(any()) }
    }

    @Test
    fun returnsFailureWhenFirebaseThrowsDuringLookupOrLog() = runTest {
        val analytics = AppAnalytics(context, mockDispatchers())

        every { FirebaseApp.getApps(context) } throws IllegalStateException("App lookup failed")
        assertEquals("Could not log analytics event.", analytics.logBotCreated().assertFailure())

        every { FirebaseApp.getApps(context) } returns listOf(mockk())
        every { FirebaseAnalytics.getInstance(context) } throws IllegalStateException("Firebase unavailable")
        assertEquals("Could not log analytics event.", analytics.logBotDeleted().assertFailure())

        val firebase = mockk<FirebaseAnalytics>()
        every { FirebaseAnalytics.getInstance(context) } returns firebase
        every { firebase.logEvent(any(), any()) } throws RuntimeException("Log failed")
        assertEquals("Could not log analytics event.", analytics.logVoiceDictationCompleted().assertFailure())

        val bundleSlot = slot<Bundle>()
        every { firebase.logEvent("backup_finished", capture(bundleSlot)) } returns Unit
        analytics.logBackupFinished(true).assertSuccess()
        assertEquals("true", bundleSlot.captured.getString("succeeded"))
    }
}
