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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.zoffl.mybot.settings.ProviderSession
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.handleFailure
import android.R as AndroidR

data class SessionServiceState(val available: Boolean = false)

class SessionService(
    private val session: ProjectSessions,
    private val providerSessions: ProviderSession,
    private val appState: AppStateService,
    private val credentials: ScreenCredentials,
    private val deviceControl: DeviceControl,
) : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(SessionServiceState())
    val state = mutableState.asStateFlow()
    private val binder = SessionBinder()
    private var foreground = false

    inner class SessionBinder : Binder() {
        val state: StateFlow<SessionServiceState> = this@SessionService.state
    }

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("session", getString(R.string.session_channel_name, BuildConfig.APP_NAME), NotificationManager.IMPORTANCE_LOW)
        )
        mutableState.value = SessionServiceState(available = true)
        appState.resetSession()
        scope.launch {
            providerSessions.state.map { it.catalog }.distinctUntilChanged().collect { catalog ->
                if (catalog != null) appState.publishCatalog(catalog)
            }
        }
        scope.launch { providerSessions.load().handleFailure { appState.initializeProviders(Result.Failure(it)) } }
        scope.launch {
            session.state.collect { state -> appState.update { it.copy(chat = state.chat, projects = state.projects) } }
        }
        scope.launch {
            credentials.initialize()
            combine(deviceControl.state, credentials.status) { device, credential -> device.connected to credential }
                .collect { (connected, credential) ->
                    appState.update { it.copy(deviceControlConnected = connected, credentialStatus = credential) }
                }
        }
        scope.launch {
            combine(session.state, providerSessions.state, deviceControl.state) { projects, providers, device ->
                when {
                    device.active -> R.string.device_control_active
                    projects.lifecycle == ChatPhase.Starting -> R.string.session_starting
                    projects.lifecycle == ChatPhase.Responding || providers.working -> R.string.session_running
                    else -> null
                }
            }.distinctUntilChanged().collect { textResource ->
                if (textResource == null) {
                    if (foreground) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        foreground = false
                    }
                } else {
                    val notification = notification(getString(textResource, BuildConfig.APP_NAME))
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
        if (intent?.action == "com.zoffl.mybot.STOP_DEVICE_CONTROL") deviceControl.stop()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        mutableState.value = SessionServiceState()
        scope.cancel()
        appState.resetSession()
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
            .setSmallIcon(AndroidR.drawable.stat_notify_chat)
            .setContentTitle(BuildConfig.APP_NAME)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (deviceControl.state.value.active) {
            val stop = PendingIntent.getService(
                this, 1, Intent(this, SessionService::class.java).setAction("com.zoffl.mybot.STOP_DEVICE_CONTROL"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, getString(R.string.device_control_stop), stop).build())
        }
        return builder.build()
    }
}
