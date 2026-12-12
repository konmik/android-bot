package com.zoffl.mybot.gateway.notifications

import android.R.drawable.stat_notify_chat
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult

sealed interface NotificationFailure {
    data object PermissionRequired : NotificationFailure
    data class Failed(val message: String) : NotificationFailure
}

class UserNotifications(private val app: Application) {
    fun post(id: String, title: String, body: String, projectFolder: String? = null): Result<Unit, NotificationFailure> =
        captureResult({ NotificationFailure.Failed(it.message ?: "Could not post the notification.") }) {
            val manager = app.getSystemService(NotificationManager::class.java)
            val channel = "user-notifications"
            manager.createNotificationChannel(NotificationChannel(channel, "${BuildConfig.APP_NAME} notifications", NotificationManager.IMPORTANCE_DEFAULT))
            if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(channel).importance == NotificationManager.IMPORTANCE_NONE) {
                return Result.Failure(NotificationFailure.PermissionRequired)
            }
            val builder = Notification.Builder(app, channel)
                .setSmallIcon(stat_notify_chat).setContentTitle(title).setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body)).setAutoCancel(true)
            app.packageManager.getLaunchIntentForPackage(app.packageName)?.let { intent ->
                intent.data = Uri.Builder().scheme("mybot").authority("notification").appendPath(id).build()
                projectFolder?.let { intent.putExtra(PROJECT_FOLDER, it) }
                builder.setContentIntent(PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
            try { manager.notify("assistant-$id", 0, builder.build()) }
            catch (_: SecurityException) { return Result.Failure(NotificationFailure.PermissionRequired) }
        }

    companion object {
        private const val PROJECT_FOLDER = "com.zoffl.mybot.notification.PROJECT_FOLDER"

        fun notificationProjectFolder(intent: Intent): String? =
            intent.takeIf { it.data?.scheme == "mybot" && it.data?.authority == "notification" && it.data?.lastPathSegment != null }
                ?.getStringExtra(PROJECT_FOLDER)?.takeIf { it.isNotBlank() }
    }
}
