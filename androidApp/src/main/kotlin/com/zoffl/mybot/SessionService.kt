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
import com.zoffl.mybot.device.DeviceControl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class SessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val binder = SessionBinder()
    private lateinit var session: ProjectSessions

    inner class SessionBinder : Binder() {
        val session: ProjectSessions get() = this@SessionService.session
    }

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("session", getString(R.string.session_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(1, notification(getString(R.string.session_starting)), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        DeviceControl.start(this)
        session = ProjectSessions(application)
        DeviceControl.bindProjects(session)
        scope.launch {
            session.lifecycle.combine(DeviceControl.active) { phase, controlling ->
                if (controlling) getString(R.string.device_control_active) else
                when (phase) {
                    ChatPhase.Starting -> getString(R.string.session_starting)
                    ChatPhase.Failed -> getString(R.string.session_unavailable)
                    else -> getString(R.string.session_running)
                }
            }.distinctUntilChanged().collect { text ->
                manager.notify(1, notification(text))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "com.zoffl.mybot.STOP_DEVICE_CONTROL") DeviceControl.stop()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        DeviceControl.unbindProjects(session)
        DeviceControl.stop()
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
        val builder = Notification.Builder(this, "session")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (DeviceControl.active.value) {
            val stop = PendingIntent.getService(
                this, 1, Intent(this, SessionService::class.java).setAction("com.zoffl.mybot.STOP_DEVICE_CONTROL"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, getString(R.string.device_control_stop), stop).build())
        }
        return builder.build()
    }
}
