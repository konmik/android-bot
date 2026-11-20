package com.zoffl.mybot.service

import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.MainActivity
import com.zoffl.mybot.R

import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.stateful.readiness.Readiness
import android.R as AndroidR

data class SessionServiceState(val available: Boolean = false)

private data class SessionNotificationState(val textResource: Int?, val autoConnect: Boolean)

class SessionService(
    private val session: ProjectChats,
    private val providerSessions: ProviderModelsClient,
    private val credentials: ScreenCredentials,
    private val deviceControl: AndroidDeviceControl,
    private val adbSetup: AndroidAdbSetup,
    private val host: AgentHostGateway,
    private val dispatcher: CoroutineDispatcher,
) : Service() {
    companion object {
        const val RECOVER_DEVICE_CONTROL = "com.zoffl.mybot.RECOVER_DEVICE_CONTROL"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(SessionServiceState())
    val state = mutableState.asStateFlow()
    private var foreground = false
    private var restartEnabled: Boolean? = null
    private var runtime: Job? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("session", getString(R.string.session_channel_name, BuildConfig.APP_NAME), NotificationManager.IMPORTANCE_LOW)
        )
        mutableState.value = SessionServiceState(available = true)
        if (adbSetup.state.value.enabled) showForeground(R.string.device_control_connecting)
        runtime = scope.launch(dispatcher) {
            var retention: String? = null
            try {
                withContext(NonCancellable) { host.retain().getOrElse { return@withContext }.also { retention = it } }
                session.restoreSelected().handleFailure { }
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    try { session.unload().handleFailure { } }
                    finally { retention?.let(host::release) }
                }
            }
        }
        scope.launch { providerSessions.load().handleFailure { } }
        scope.launch { credentials.initialize() }
        scope.launch {
            combine(session.state, providerSessions.state, deviceControl.state, adbSetup.state) { projects, providers, device, adb ->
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
                val textResource = when {
                    deviceActive -> R.string.device_control_active
                    projects.lifecycle == ChatPhase.Starting -> R.string.session_starting
                    projects.lifecycle == ChatPhase.Responding || projects.lifecycle == ChatPhase.Finishing || providersWorking -> R.string.session_running
                    adb.enabled && device is Readiness.Ready && device.state.connected -> R.string.device_control_connected
                    adb.enabled -> R.string.device_control_connecting
                    else -> null
                }
                SessionNotificationState(textResource, adb.enabled)
            }.distinctUntilChanged().collect { notificationState ->
                notificationState.textResource?.let(::showForeground)
                if (restartEnabled != null && restartEnabled != notificationState.autoConnect) {
                    restartEnabled = notificationState.autoConnect
                    startService(Intent(this@SessionService, SessionService::class.java))
                }
                if (notificationState.textResource == null) {
                    if (foreground) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        foreground = false
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "com.zoffl.mybot.STOP_DEVICE_CONTROL") deviceControl.stop()
        val enabled = adbSetup.state.value.enabled
        restartEnabled = enabled
        if (!enabled && (intent == null || intent.action == RECOVER_DEVICE_CONTROL)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return if (enabled) START_STICKY else START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onDestroy() {
        mutableState.value = SessionServiceState()
        runtime?.cancel()
        runBlocking(dispatcher) { runtime?.join() }
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun showForeground(textResource: Int) {
        val notification = notification(getString(textResource, BuildConfig.APP_NAME))
        if (foreground) getSystemService(NotificationManager::class.java).notify(1, notification)
        else {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            foreground = true
        }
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
