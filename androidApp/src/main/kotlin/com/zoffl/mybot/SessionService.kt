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
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.settings.ScreenCredentials
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.settings.ProviderModelsClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import com.zoffl.mybot.settings.ProviderClientContext
import org.koin.android.ext.android.get
import org.koin.core.parameter.parametersOf

class SessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val binder = SessionBinder()
    private lateinit var session: ProjectSessions
    private lateinit var providers: ProviderModelsClient
    private var available = false
    private var foreground = false

    inner class SessionBinder : Binder() {
        val session: ProjectSessions get() = this@SessionService.session
        val providers: ProviderModelsClient get() = this@SessionService.providers
        val available: Boolean get() = this@SessionService.available
    }

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("session", getString(R.string.session_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        DeviceControl.start(this)
        session = get<ProjectSessions>()
        providers = get<ProviderModelsClient> { parametersOf(ProviderClientContext(session::providerContext)) }
        available = true
        val appState = get<AppStateService>()
        appState.resetSession()
        scope.launch {
            combine(session.state, session.projects) { chat, projects -> chat to projects }
                .collect { (chat, projects) -> appState.update { it.copy(chat = chat, projects = projects) } }
        }
        scope.launch {
            combine(providers.catalog, providers.failure, providers.auth) { catalog, failure, auth ->
                Triple(catalog, failure, auth)
            }.collect { (catalog, failure, auth) -> appState.publishProviders(catalog, failure, auth) }
        }
        scope.launch {
            val credentials = get<ScreenCredentials>()
            credentials.initialize()
            combine(DeviceControl.connected, credentials.status) { connected, credential -> connected to credential }
                .collect { (connected, credential) ->
                    appState.update { it.copy(deviceControlConnected = connected, credentialStatus = credential) }
                }
        }
        scope.launch {
            get<AppUiVisibility>().visible.collect { visible ->
                session.setUiVisible(visible)
                providers.setUiVisible(visible)
            }
        }
        scope.launch {
            combine(session.lifecycle, providers.working, DeviceControl.active) { phase, providerWorking, controlling ->
                when {
                    controlling -> R.string.device_control_active
                    phase == ChatPhase.Starting -> R.string.session_starting
                    phase == ChatPhase.Responding || providerWorking -> R.string.session_running
                    else -> null
                }
            }.distinctUntilChanged().collect { textResource ->
                if (textResource == null) {
                    if (foreground) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        foreground = false
                    }
                } else {
                    val notification = notification(getString(textResource))
                    if (foreground) {
                        manager.notify(1, notification)
                    } else {
                        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                        foreground = true
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "com.zoffl.mybot.STOP_DEVICE_CONTROL") DeviceControl.stop()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        available = false
        scope.cancel()
        providers.close()
        get<AppStateService>().resetSession()
        session.setUiVisible(false)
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
