package com.zoffl.android.bot.gateway.analytics

import android.content.Context
import android.os.Bundle
import com.google.firebase.FirebaseApp
import com.google.firebase.analytics.FirebaseAnalytics
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import kotlinx.coroutines.withContext

private const val MAX_ANALYTICS_PARAM_LENGTH = 40
private val INVALID_PARAM_CHARS = Regex("[^a-z0-9_-]")

private fun scheduleKind(schedule: TaskSchedule): String = when (schedule) {
    is TaskSchedule.At -> "once"
    is TaskSchedule.Cron -> "cron"
}

private fun taskActionKind(action: TaskAction): String = when (action) {
    is TaskAction.Pi -> "pi"
    is TaskAction.Shell -> "shell"
    is TaskAction.AndroidIntent -> "intent"
}

private fun normalizedAuthMethod(method: String): String = when (method.trim().lowercase()) {
    "oauth" -> "oauth"
    "api_key" -> "api_key"
    else -> "other"
}

private fun sanitizeParameterValue(value: String): String? =
    value.trim().lowercase().replace(INVALID_PARAM_CHARS, "_").take(MAX_ANALYTICS_PARAM_LENGTH).ifEmpty { null }

private fun analyticsBundle(parameters: Array<out Pair<String, String?>>): Bundle? {
    val bundle = Bundle()
    for ((key, value) in parameters) {
        if (value != null) bundle.putString(key, value)
    }
    return if (bundle.isEmpty) null else bundle
}

class AppAnalytics(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    suspend fun logScheduledTaskCreated(schedule: TaskSchedule, action: TaskAction): Result<Unit, String> =
        logEvent(
            "scheduled_task_created",
            "schedule_kind" to scheduleKind(schedule),
            "action_kind" to taskActionKind(action),
        )

    suspend fun logScheduledTaskFinished(action: TaskAction, status: String): Result<Unit, String> =
        logEvent(
            "scheduled_task_finished",
            "action_kind" to taskActionKind(action),
            "status" to sanitizeParameterValue(status),
        )

    suspend fun logScheduledTaskCancelled(): Result<Unit, String> = logEvent("scheduled_task_cancelled")

    suspend fun logScheduledTaskDeleted(): Result<Unit, String> = logEvent("scheduled_task_deleted")

    suspend fun logBotCreated(): Result<Unit, String> = logEvent("bot_created")

    suspend fun logBotDeleted(): Result<Unit, String> = logEvent("bot_deleted")

    suspend fun logChatMessageSent(isOpenChat: Boolean, hasAttachments: Boolean): Result<Unit, String> =
        logEvent(
            "chat_message_sent",
            "origin" to if (isOpenChat) "open_chat" else "bot",
            "has_attachments" to hasAttachments.toString(),
        )

    suspend fun logSetupCompleted(): Result<Unit, String> = logEvent("setup_completed")

    suspend fun logProviderAuthCompleted(method: String): Result<Unit, String> =
        logSetupStep("provider_auth", normalizedAuthMethod(method))

    suspend fun logDefaultModelSelected(): Result<Unit, String> = logSetupStep("default_model")

    suspend fun logDeviceControlConnected(): Result<Unit, String> = logSetupStep("device_control")

    suspend fun logWebSearchConfigured(engineId: String): Result<Unit, String> =
        logSetupStep("web_search", sanitizeParameterValue(engineId))

    suspend fun logScreenCredentialSaved(kind: CredentialKind): Result<Unit, String> =
        logSetupStep("screen_credential", kind.name.lowercase())

    suspend fun logBackupFinished(succeeded: Boolean): Result<Unit, String> =
        logEvent("backup_finished", "succeeded" to succeeded.toString())

    suspend fun logVoiceDictationCompleted(): Result<Unit, String> = logEvent("voice_dictation_completed")

    private suspend fun logSetupStep(step: String, detail: String? = null): Result<Unit, String> =
        logEvent("setup_step_completed", "step" to step, "detail" to detail)

    private suspend fun logEvent(name: String, vararg parameters: Pair<String, String?>): Result<Unit, String> =
        withContext(dispatchers.io) {
            captureResult("Could not log analytics event.") {
                if (FirebaseApp.getApps(context).isEmpty()) return@withContext Result.Failure("Firebase is not initialized.")
                FirebaseAnalytics.getInstance(context).logEvent(name, analyticsBundle(parameters))
            }
        }
}
