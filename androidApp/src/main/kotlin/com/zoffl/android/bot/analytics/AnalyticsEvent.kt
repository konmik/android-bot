package com.zoffl.android.bot.analytics

import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.projects.OPEN_CHAT_CWD

sealed interface AppEvent

sealed interface SetupAppEvent : AppEvent {
    data object SetupCompleted : SetupAppEvent
    data object ModelSetupCompleted : SetupAppEvent
    data object DeviceControlSetupCompleted : SetupAppEvent
    data class ScreenCredentialSetupCompleted(val kind: CredentialKind) : SetupAppEvent
    data class WebSearchSetupCompleted(val engineId: String) : SetupAppEvent
}

sealed interface ScheduleAppEvent : AppEvent {
    data class ScheduledTaskCreated(val schedule: TaskSchedule, val action: TaskAction) : ScheduleAppEvent
    data object ScheduledTaskCancelled : ScheduleAppEvent
    data object ScheduledTaskDeleted : ScheduleAppEvent
    data class ScheduledTaskFinished(val action: TaskAction, val status: String) : ScheduleAppEvent
}

enum class AiReportReason {
    Harmful,
    Hate,
    Explicit,
    Misleading,
    Other,
}

sealed interface CoreAppEvent : AppEvent {
    data class AiContentReported(val reason: AiReportReason) : CoreAppEvent
    data class BackupFinished(val succeeded: Boolean) : CoreAppEvent
    data object BotCreated : CoreAppEvent
    data object BotDeleted : CoreAppEvent
    data class ChatMessageSent(val cwd: String, val hasAttachments: Boolean) : CoreAppEvent
    data object VoiceDictationCompleted : CoreAppEvent
}

data class ModelSelected(val provider: String, val modelId: String? = null) : AppEvent

data class FirebaseEvent(
    val name: String,
    val params: Map<String, String> = emptyMap(),
)

fun toFirebaseEvent(event: AppEvent): FirebaseEvent = when (event) {
    is SetupAppEvent -> toSetupFirebaseEvent(event)
    is ScheduleAppEvent -> toScheduleFirebaseEvent(event)
    is CoreAppEvent -> toCoreFirebaseEvent(event)
    is ModelSelected -> toModelSelectedFirebaseEvent(event)
}

private fun toModelSelectedFirebaseEvent(event: ModelSelected): FirebaseEvent {
    val base = mapOf("provider" to event.provider)
    val modelId = event.modelId?.takeIf(String::isNotBlank)
    return FirebaseEvent("model_selected", if (modelId != null) base + ("model_id" to modelId) else base)
}

private fun toSetupFirebaseEvent(event: SetupAppEvent): FirebaseEvent = when (event) {
    SetupAppEvent.SetupCompleted -> FirebaseEvent("setup_completed")
    SetupAppEvent.ModelSetupCompleted -> FirebaseEvent("setup_step_completed", mapOf("step" to "model"))
    SetupAppEvent.DeviceControlSetupCompleted -> FirebaseEvent("setup_step_completed", mapOf("step" to "device_control"))
    is SetupAppEvent.ScreenCredentialSetupCompleted -> FirebaseEvent(
        "setup_step_completed",
        mapOf("step" to "screen_credential", "detail" to event.kind.name.lowercase()),
    )
    is SetupAppEvent.WebSearchSetupCompleted -> FirebaseEvent(
        "setup_step_completed",
        mapOf("step" to "web_search", "detail" to event.engineId),
    )
}

private fun toScheduleFirebaseEvent(event: ScheduleAppEvent): FirebaseEvent = when (event) {
    is ScheduleAppEvent.ScheduledTaskCreated -> FirebaseEvent(
        "scheduled_task_created",
        mapOf("schedule_kind" to scheduleKind(event.schedule), "action_kind" to actionKind(event.action)),
    )
    ScheduleAppEvent.ScheduledTaskCancelled -> FirebaseEvent("scheduled_task_cancelled")
    ScheduleAppEvent.ScheduledTaskDeleted -> FirebaseEvent("scheduled_task_deleted")
    is ScheduleAppEvent.ScheduledTaskFinished -> FirebaseEvent(
        "scheduled_task_finished",
        mapOf("action_kind" to actionKind(event.action), "status" to event.status),
    )
}

private fun toCoreFirebaseEvent(event: CoreAppEvent): FirebaseEvent = when (event) {
    is CoreAppEvent.AiContentReported -> FirebaseEvent("ai_content_reported", mapOf("reason" to event.reason.name.lowercase()))
    is CoreAppEvent.BackupFinished -> FirebaseEvent("backup_finished", mapOf("succeeded" to event.succeeded.toString()))
    CoreAppEvent.BotCreated -> FirebaseEvent("bot_created")
    CoreAppEvent.BotDeleted -> FirebaseEvent("bot_deleted")
    is CoreAppEvent.ChatMessageSent -> FirebaseEvent(
        "chat_message_sent",
        mapOf("origin" to chatOrigin(event.cwd), "has_attachments" to event.hasAttachments.toString()),
    )
    CoreAppEvent.VoiceDictationCompleted -> FirebaseEvent("voice_dictation_completed")
}

private fun chatOrigin(cwd: String): String =
    if (cwd == OPEN_CHAT_CWD) "open_chat" else "bot"

private fun scheduleKind(schedule: TaskSchedule): String = when (schedule) {
    is TaskSchedule.At -> "once"
    is TaskSchedule.Cron -> "cron"
}

private fun actionKind(action: TaskAction): String = when (action) {
    is TaskAction.Pi -> "pi"
    is TaskAction.Shell -> "shell"
    is TaskAction.AndroidIntent -> "intent"
}
