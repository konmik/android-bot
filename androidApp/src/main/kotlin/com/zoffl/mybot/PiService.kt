package com.zoffl.mybot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.projects.ProjectSessions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class PiService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val binder = SessionBinder()
    private lateinit var session: ProjectSessions

    inner class SessionBinder : Binder() {
        val session: ProjectSessions get() = this@PiService.session
    }

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("pi-session", "MyBot session", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(1, notification("Starting MyBot"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        session = ProjectSessions(application)
        scope.launch {
            session.state.map { state ->
                when (state.phase) {
                    ChatPhase.Starting -> "Starting MyBot"
                    ChatPhase.Failed -> "Session unavailable. Open the app for details."
                    else -> "MyBot is running. Tap to return to chat."
                }
            }.distinctUntilChanged().collect { text ->
                manager.notify(1, notification(text))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        scope.cancel()
        session.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val contentIntent = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, "pi-session")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("MyBot")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}
