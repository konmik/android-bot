package com.zoffl.mybot.gateway.notifications

import com.zoffl.mybot.BuildConfig
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Application
import android.content.Intent
import android.net.Uri
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.gateway.projects.ProjectStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import android.R.drawable.stat_notify_chat

private data class NotificationMessage(val title: String, val body: String, val projectId: String?)

class UserNotifications(private val context: Application, private val projects: ProjectStore) {
    fun post(requestId: String, args: JsonObject, cwd: String? = null): Result<JsonObject, DeviceError> {
        return captureResult({ DeviceError("notification_failed", it.message ?: "Could not post the notification.") }) {
        fun text(name: String): Result<String, DeviceError> {
            val value = args[name] as? JsonPrimitive
            if (value == null || !value.isString || value.content.isBlank()) {
                return Result.Failure(DeviceError("invalid_argument", "$name must be a nonempty string."))
            }
            return Result.Success(value.content)
        }
        val bot = if ("bot" in args) text("bot").getOrElse { return Result.Failure(it) } else null
        val folder = bot ?: cwd?.takeIf { it.startsWith("/projects/") }?.removePrefix("/projects/")?.substringBefore('/')
        val projectId = if (folder != null) {
            val project = projects.load().getOrElse { return Result.Failure(DeviceError("notification_failed", it)) }.projects.firstOrNull { it.folder == folder }
            if (bot != null && project == null) return Result.Failure(DeviceError("unknown_bot", "No bot has folder $bot."))
            project?.id
        } else null
        val message = NotificationMessage(text("title").getOrElse { return Result.Failure(it) }, text("body").getOrElse { return Result.Failure(it) }, projectId)
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = "user-notifications"
        manager.createNotificationChannel(NotificationChannel(channel, "${BuildConfig.APP_NAME} notifications", NotificationManager.IMPORTANCE_DEFAULT))
        if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(channel).importance == NotificationManager.IMPORTANCE_NONE) {
            return Result.Failure(DeviceError("permission_required", "Allow ${BuildConfig.APP_NAME} notifications in Android Settings."))
        }
        val builder = Notification.Builder(context, channel)
            .setSmallIcon(stat_notify_chat)
            .setContentTitle(message.title)
            .setContentText(message.body)
            .setStyle(Notification.BigTextStyle().bigText(message.body))
            .setAutoCancel(true)
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { intent ->
            intent.data = Uri.Builder().scheme("mybot").authority("notification").appendPath(requestId).build()
            message.projectId?.let { intent.putExtra(PROJECT_ID, it) }
            builder.setContentIntent(PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        try {
            manager.notify("assistant-$requestId", 0, builder.build())
        } catch (_: SecurityException) {
            return Result.Failure(DeviceError("permission_required", "Allow ${BuildConfig.APP_NAME} notifications in Android Settings."))
        }
        buildJsonObject { put("posted", true) }
        }
    }

    companion object {
        private const val PROJECT_ID = "com.zoffl.mybot.notification.PROJECT_ID"

        fun notificationProjectId(intent: Intent): String? {
            val projectId = intent.getStringExtra(PROJECT_ID)?.takeIf { it.isNotBlank() } ?: return null
            val notification = intent.data?.takeIf { it.scheme == "mybot" && it.authority == "notification" } ?: return null
            if (notification.lastPathSegment == null) return null
            return projectId
        }
    }
}
