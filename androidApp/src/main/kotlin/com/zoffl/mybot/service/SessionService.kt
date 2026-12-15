package com.zoffl.mybot.service

import android.R as AndroidR
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.MainActivity
import com.zoffl.mybot.R
import com.zoffl.mybot.di.MainDispatcher
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.HostRetentionId
import com.zoffl.mybot.service.device.DeviceSocketServer
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SessionNotificationPhase { AppVisible, BackgroundWorking, BackgroundIdle }

private data class SessionNotificationState(
    val textResource: Int,
    val deviceActive: Boolean,
    val phase: SessionNotificationPhase,
    val visibilityRevision: Long,
)

class SessionService(
    private val session: ProjectChats,
    private val providerSessions: ProviderModelsClient,
    private val credentials: ScreenCredentials,
    private val deviceControl: AndroidDeviceControl,
    private val adbSetup: AndroidAdbSetup,
    private val host: AgentHostGateway,
    private val socketServer: DeviceSocketServer,
    private val mainDispatcher: MainDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    private val visibility: AppVisibility,
) : Service() {
    companion object {
        const val RECOVER_DEVICE_CONTROL = "com.zoffl.mybot.RECOVER_DEVICE_CONTROL"
    }

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val collectors = mutableListOf<Job>()
    private var foreground = false
    private var runtime: Job? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("session", getString(R.string.session_channel_name, BuildConfig.APP_NAME), NotificationManager.IMPORTANCE_LOW)
        )
        if (adbSetup.state.value.enabled) showForeground(R.string.device_control_connecting, false)
        scope.launch(ioDispatcher) { socketServer.start().handleFailure { Log.w("SessionService", it) } }
        scope.launch(ioDispatcher) { adbSetup.start() }
        runtime = scope.launch(ioDispatcher) {
            val retention: HostRetentionId = host.retain().getOrElse {
                Log.w("SessionService", it)
                return@launch
            }
            try {
                session.restoreSelected().handleFailure { Log.w("SessionService", it) }
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    try { session.unload().handleFailure { Log.w("SessionService", it) } }
                    finally { host.release(retention) }
                }
            }
        }
        scope.launch { providerSessions.load().handleFailure { Log.w("SessionService", it) } }
        scope.launch { credentials.initialize() }
        collectors += scope.launch {
            adbSetup.state.map { it.enabled }.distinctUntilChanged().drop(1).collect {
                startService(Intent(this@SessionService, SessionService::class.java))
            }
        }
        collectors += scope.launch {
            var previousPhase: Pair<SessionNotificationPhase, Long>? = null
            var idleTimer: Job? = null
            combine(session.state, providerSessions.state, deviceControl.state, adbSetup.state, visibility.state) { projects, providers, device, adb, app ->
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
                val sessionsWorking = projects.lifecycle == ChatPhase.Starting || projects.lifecycle == ChatPhase.Responding || projects.lifecycle == ChatPhase.Finishing
                val textResource = when {
                    deviceActive -> R.string.device_control_active
                    projects.lifecycle == ChatPhase.Starting -> R.string.session_starting
                    projects.lifecycle == ChatPhase.Responding || projects.lifecycle == ChatPhase.Finishing -> R.string.session_running
                    providers is Readiness.Loading -> R.string.session_loading_providers
                    providersWorking -> R.string.session_updating_providers
                    adb.enabled && device is Readiness.Ready && device.state.connected -> R.string.device_control_connected
                    adb.enabled -> R.string.device_control_connecting
                    else -> R.string.session_idle
                }
                val phase = when {
                    app.visible -> SessionNotificationPhase.AppVisible
                    deviceActive || sessionsWorking || providersWorking -> SessionNotificationPhase.BackgroundWorking
                    else -> SessionNotificationPhase.BackgroundIdle
                }
                SessionNotificationState(textResource, deviceActive, phase, app.revision)
            }.distinctUntilChanged().collect { state ->
                val key = state.phase to state.visibilityRevision
                val phaseChanged = key != previousPhase
                previousPhase = key
                when (state.phase) {
                    SessionNotificationPhase.AppVisible -> {
                        idleTimer?.cancel()
                        idleTimer = null
                        hideForeground()
                    }
                    SessionNotificationPhase.BackgroundWorking -> {
                        idleTimer?.cancel()
                        idleTimer = null
                        showForeground(state.textResource, state.deviceActive)
                    }
                    SessionNotificationPhase.BackgroundIdle -> {
                        if (phaseChanged) {
                            idleTimer?.cancel()
                            showForeground(state.textResource, state.deviceActive)
                            idleTimer = launch {
                                delay(5.minutes)
                                hideForeground()
                            }
                        } else if (foreground) {
                            showForeground(state.textResource, state.deviceActive)
                        }
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "com.zoffl.mybot.STOP_DEVICE_CONTROL") deviceControl.stop()
        val enabled = adbSetup.state.value.enabled
        if (!enabled && (intent == null || intent.action == RECOVER_DEVICE_CONTROL)) {
            hideForeground()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return if (enabled) START_STICKY else START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onDestroy() {
        collectors.forEach { it.cancel() }
        collectors.clear()
        runtime?.cancel()
        scope.cancel()
        hideForeground()
        super.onDestroy()
    }

    private fun showForeground(textResource: Int, deviceActive: Boolean) {
        val notification = notification(getString(textResource), deviceActive)
        if (foreground) getSystemService(NotificationManager::class.java).notify(1, notification)
        else {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            foreground = true
        }
    }

    private fun hideForeground() {
        if (!foreground) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
    }

    private fun notification(text: String, deviceActive: Boolean): Notification {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val contentIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, "session")
            .setSmallIcon(AndroidR.drawable.stat_notify_chat)
            .setContentTitle(BuildConfig.APP_NAME)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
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
