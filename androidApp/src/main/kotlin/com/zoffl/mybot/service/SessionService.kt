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
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.device.DeviceControl
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.stateful.readiness.Readiness
import android.R as AndroidR

data class SessionServiceState(val available: Boolean = false)

class SessionService(
    private val session: ProjectChats,
    private val providerSessions: ProviderModelsClient,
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
        scope.launch { providerSessions.load().handleFailure { } }
        scope.launch { credentials.initialize() }
        scope.launch {
            combine(session.state, providerSessions.state, deviceControl.state) { projects, providers, device ->
                val deviceActive = when (device) {
                    is Readiness.Ready -> device.state.active
                    is Readiness.Partial -> device.state.active
                    Readiness.Loading, Readiness.NotSetUp -> false
                }
                val providersWorking = when (providers) {
                    is Readiness.Ready -> providers.state.working
                    is Readiness.Partial -> providers.state.working
                    Readiness.Loading -> true
                    Readiness.NotSetUp -> false
                }
                when {
                    deviceActive -> R.string.device_control_active
                    projects.lifecycle == ChatPhase.Starting -> R.string.session_starting
                    projects.lifecycle == ChatPhase.Responding || providersWorking -> R.string.session_running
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

    override fun onBind(intent: Intent): IBinder {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { session.setUiVisible(true) }
        providerSessions.setUiVisible(true)
        return binder
    }

    override fun onUnbind(intent: Intent): Boolean {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { session.setUiVisible(false) } }
        providerSessions.setUiVisible(false)
        return false
    }

    override fun onDestroy() {
        mutableState.value = SessionServiceState()
        scope.cancel()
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
        val deviceActive = when (val device = deviceControl.state.value) {
            is Readiness.Ready -> device.state.active
            is Readiness.Partial -> device.state.active
            Readiness.Loading, Readiness.NotSetUp -> false
        }
        if (deviceActive) {
            val stop = PendingIntent.getService(
                this, 1, Intent(this, SessionService::class.java).setAction("com.zoffl.mybot.STOP_DEVICE_CONTROL"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, getString(R.string.device_control_stop), stop).build())
        }
        return builder.build()
    }
}
