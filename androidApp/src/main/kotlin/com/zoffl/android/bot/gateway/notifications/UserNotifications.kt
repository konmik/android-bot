package com.zoffl.android.bot.gateway.notifications

import com.zoffl.android.bot.util.AppDispatchers
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import kotlinx.coroutines.withContext

sealed interface NotificationFailure {
    data object PermissionRequired : NotificationFailure
    data class Failed(val message: String) : NotificationFailure
}

class UserNotifications(private val app: Application, private val dispatchers: AppDispatchers) {
    suspend fun post(id: String, title: String, body: String, projectFolder: String? = null): Result<Unit, NotificationFailure> =
        withContext(dispatchers.io) {
            postBlocking(id, title, body, projectFolder)
        }

    private fun postBlocking(
        id: String,
        title: String,
        body: String,
        projectFolder: String?,
    ): Result<Unit, NotificationFailure> = captureResult(::postFailure) {
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = "user-notifications"
        manager.createNotificationChannel(
            NotificationChannel(
                channel,
                app.getString(R.string.user_notifications_channel_name, BuildConfig.APP_NAME),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        if (!canPostNotifications(manager, channel)) return Result.Failure(NotificationFailure.PermissionRequired)
        val notification = buildNotification(channel, id, title, body, projectFolder)
        notifySafely(manager, id, notification)
    }.getOrElse { Result.Failure(it) }

    private fun postFailure(error: Exception): NotificationFailure =
        NotificationFailure.Failed(error.message ?: "Could not post the notification.")

    private fun canPostNotifications(manager: NotificationManager, channel: String): Boolean =
        manager.areNotificationsEnabled() && manager.getNotificationChannel(channel).importance != NotificationManager.IMPORTANCE_NONE

    private fun buildNotification(
        channel: String,
        id: String,
        title: String,
        body: String,
        projectFolder: String?,
    ): Notification {
        val builder = Notification.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle(title).setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body)).setAutoCancel(true)
        attachLaunchIntent(builder, id, projectFolder)
        return builder.build()
    }

    private fun attachLaunchIntent(builder: Notification.Builder, id: String, projectFolder: String?) {
        val intent = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return
        intent.data = Uri.Builder().scheme("com.zoffl.android.bot").authority("notification").appendPath(id).build()
        if (projectFolder != null) intent.putExtra(PROJECT_FOLDER, projectFolder)
        builder.setContentIntent(PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
    }

    private fun notifySafely(
        manager: NotificationManager,
        id: String,
        notification: Notification,
    ): Result<Unit, NotificationFailure> = try {
        manager.notify("assistant-$id", 0, notification)
        Result.Success(Unit)
    } catch (_: SecurityException) {
        Result.Failure(NotificationFailure.PermissionRequired)
    }

    fun notificationProjectFolder(intent: Intent): String? {
        if (!isNotificationIntent(intent.data)) return null
        val folder = intent.getStringExtra(PROJECT_FOLDER) ?: return null
        return if (folder.isNotBlank()) folder else null
    }

    private fun isNotificationIntent(data: Uri?): Boolean {
        if (data == null) return false
        return hasNotificationOrigin(data) && data.lastPathSegment != null
    }

    private fun hasNotificationOrigin(data: Uri): Boolean =
        data.scheme == "com.zoffl.android.bot" && data.authority == "notification"

    private companion object {
        const val PROJECT_FOLDER = "com.zoffl.android.bot.notification.PROJECT_FOLDER"
    }
}
