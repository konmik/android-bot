package com.zoffl.android.bot.analytics

import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.projects.OPEN_CHAT_CWD
import org.junit.Assert.assertEquals
import org.junit.Test

class AnalyticsEventTest {
    @Test
    fun mapsSetupEvents() {
        assertEquals(FirebaseEvent("setup_completed"), toFirebaseEvent(SetupAppEvent.SetupCompleted))
        assertEquals(
            FirebaseEvent("setup_step_completed", mapOf("step" to "model")),
            toFirebaseEvent(SetupAppEvent.ModelSetupCompleted),
        )
        assertEquals(
            FirebaseEvent("setup_step_completed", mapOf("step" to "device_control")),
            toFirebaseEvent(SetupAppEvent.DeviceControlSetupCompleted),
        )
        assertEquals(
            FirebaseEvent("setup_step_completed", mapOf("step" to "screen_credential", "detail" to "pin")),
            toFirebaseEvent(SetupAppEvent.ScreenCredentialSetupCompleted(CredentialKind.Pin)),
        )
        assertEquals(
            FirebaseEvent("setup_step_completed", mapOf("step" to "screen_credential", "detail" to "password")),
            toFirebaseEvent(SetupAppEvent.ScreenCredentialSetupCompleted(CredentialKind.Password)),
        )
        assertEquals(
            FirebaseEvent("setup_step_completed", mapOf("step" to "screen_credential", "detail" to "none")),
            toFirebaseEvent(SetupAppEvent.ScreenCredentialSetupCompleted(CredentialKind.None)),
        )
        assertEquals(
            FirebaseEvent("setup_step_completed", mapOf("step" to "web_search", "detail" to "brave")),
            toFirebaseEvent(SetupAppEvent.WebSearchSetupCompleted("brave")),
        )
    }

    @Test
    fun mapsScheduleEvents() {
        val once = TaskSchedule.At("2026-01-01T00:00:00Z")
        val cron = TaskSchedule.Cron("0 9 * * *", "UTC")
        val pi = TaskAction.Pi("hi")
        val shell = TaskAction.Shell("echo ok")
        val intent = TaskAction.AndroidIntent(IntentLaunchSpec(action = "android.settings.SETTINGS"))

        assertEquals(
            FirebaseEvent("scheduled_task_created", mapOf("schedule_kind" to "once", "action_kind" to "pi")),
            toFirebaseEvent(ScheduleAppEvent.ScheduledTaskCreated(once, pi)),
        )
        assertEquals(
            FirebaseEvent("scheduled_task_created", mapOf("schedule_kind" to "cron", "action_kind" to "shell")),
            toFirebaseEvent(ScheduleAppEvent.ScheduledTaskCreated(cron, shell)),
        )
        assertEquals(
            FirebaseEvent("scheduled_task_created", mapOf("schedule_kind" to "once", "action_kind" to "intent")),
            toFirebaseEvent(ScheduleAppEvent.ScheduledTaskCreated(once, intent)),
        )
        assertEquals(FirebaseEvent("scheduled_task_cancelled"), toFirebaseEvent(ScheduleAppEvent.ScheduledTaskCancelled))
        assertEquals(FirebaseEvent("scheduled_task_deleted"), toFirebaseEvent(ScheduleAppEvent.ScheduledTaskDeleted))
        assertEquals(
            FirebaseEvent("scheduled_task_finished", mapOf("action_kind" to "pi", "status" to "completed")),
            toFirebaseEvent(ScheduleAppEvent.ScheduledTaskFinished(pi, "completed")),
        )
        assertEquals(
            FirebaseEvent("scheduled_task_finished", mapOf("action_kind" to "intent", "status" to "dispatched")),
            toFirebaseEvent(ScheduleAppEvent.ScheduledTaskFinished(intent, "dispatched")),
        )
    }

    @Test
    fun mapsCoreEvents() {
        assertEquals(
            FirebaseEvent("backup_finished", mapOf("succeeded" to "true")),
            toFirebaseEvent(CoreAppEvent.BackupFinished(true)),
        )
        assertEquals(
            FirebaseEvent("backup_finished", mapOf("succeeded" to "false")),
            toFirebaseEvent(CoreAppEvent.BackupFinished(false)),
        )
        assertEquals(FirebaseEvent("bot_created"), toFirebaseEvent(CoreAppEvent.BotCreated))
        assertEquals(FirebaseEvent("bot_deleted"), toFirebaseEvent(CoreAppEvent.BotDeleted))
        assertEquals(
            FirebaseEvent("chat_message_sent", mapOf("origin" to "open_chat", "has_attachments" to "false")),
            toFirebaseEvent(CoreAppEvent.ChatMessageSent(OPEN_CHAT_CWD, hasAttachments = false)),
        )
        assertEquals(
            FirebaseEvent("chat_message_sent", mapOf("origin" to "bot", "has_attachments" to "true")),
            toFirebaseEvent(CoreAppEvent.ChatMessageSent("/projects/alpha", hasAttachments = true)),
        )
        assertEquals(FirebaseEvent("voice_dictation_completed"), toFirebaseEvent(CoreAppEvent.VoiceDictationCompleted))
        assertEquals(
            FirebaseEvent("model_selected", mapOf("provider" to "openai", "model_id" to "gpt-5.4")),
            toFirebaseEvent(ModelSelected("openai", "gpt-5.4")),
        )
        assertEquals(
            FirebaseEvent("model_selected", mapOf("provider" to "openai")),
            toFirebaseEvent(ModelSelected("openai", null)),
        )
        assertEquals(
            FirebaseEvent("model_selected", mapOf("provider" to "openai")),
            toFirebaseEvent(ModelSelected("openai", "   ")),
        )
    }
}
