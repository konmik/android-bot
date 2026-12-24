package com.zoffl.mybot.service

import android.app.ForegroundServiceStartNotAllowedException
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
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.HostRetentionId
import com.zoffl.mybot.service.device.DeviceSocketServer
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.VirtualScreenSettings
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SessionService(
    private val session: ProjectChats,
    private val providerSessions: ProviderModelsClient,
    private val credentials: ScreenCredentials,
    private val deviceControl: AndroidDeviceControl,
    private val adbSetup: AndroidAdbSetup,
    private val virtualScreenSettings: VirtualScreenSettings,
    private val host: AgentHostGateway,
    private val socketServer: DeviceSocketServer,
    private val dispatchers: AppDispatchers,
    private val visibility: AppVisibility,
) : Service() {
    companion object {
        const val RECOVER_DEVICE_CONTROL = "com.zoffl.mybot.RECOVER_DEVICE_CONTROL"
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("SessionService", "Unexpected session service failure.", error)
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate + exceptionHandler)
    private val notificationTracker = SessionNotificationTracker(
        scope,
        session,
        providerSessions,
        deviceControl,
        visibility,
    )
    private val collectors = mutableListOf<Job>()
    private var foreground = false
    private var setupLoaded = false
    private var runtime: Job? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("session", getString(R.string.session_channel_name, BuildConfig.APP_NAME), NotificationManager.IMPORTANCE_LOW)
        )
        if (adbSetup.state.value.enabled) showForeground(R.string.session_idle, false)
        scope.launch {
            withContext(dispatchers.io) { adbSetup.start() }
            setupLoaded = true
        }
        scope.launch(dispatchers.io) { virtualScreenSettings.ensureLoaded() }
        runtime = scope.launch(dispatchers.io) {
            socketServer.start().handleFailure { Log.w("SessionService", it) }
            val retention: HostRetentionId = host.retain().getOrElse {
                Log.w("SessionService", it)
                return@launch
            }
            try {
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
            notificationTracker.state.collect { notification ->
                when (notification) {
                    is SessionNotification.Hidden -> hideForeground()
                    is SessionNotification.Visible -> showForeground(notification.textResource, notification.deviceActive)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        handleStopAction(intent)
        if (isRecoveryStart(intent)) return handleRecoveryStart(startId)
        return if (adbSetup.state.value.enabled) START_STICKY else START_NOT_STICKY
    }

    private fun handleStopAction(intent: Intent?) {
        if (intent?.action == "com.zoffl.mybot.STOP_DEVICE_CONTROL") deviceControl.stop()
    }

    private fun isRecoveryStart(intent: Intent?): Boolean =
        intent == null || intent.action == RECOVER_DEVICE_CONTROL

    private fun handleRecoveryStart(startId: Int): Int {
        val setup = adbSetup.state.value
        if (setup.started || setupLoaded) return finishRecoveryStart(setup.enabled, startId)
        scope.launch {
            val enabled = withContext(dispatchers.io) { adbSetup.start() }
            setupLoaded = true
            finishRecoveryStart(enabled, startId)
        }
        return START_STICKY
    }

    private fun finishRecoveryStart(enabled: Boolean, startId: Int): Int {
        if (enabled) return START_STICKY
        hideForeground()
        stopSelf(startId)
        return START_NOT_STICKY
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
        if (foreground) {
            captureResult("Could not update foreground notification.") {
                getSystemService(NotificationManager::class.java).notify(1, notification)
            }.handleFailure { Log.w("SessionService", it) }
        } else {
            try {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                foreground = true
            } catch (error: ForegroundServiceStartNotAllowedException) {
                Log.w("SessionService", "Could not start foreground notification.", error)
            }
        }
    }

    private fun hideForeground() {
        if (!foreground) return
        captureResult("Could not stop foreground notification.") {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }.handleFailure { Log.w("SessionService", it) }
        foreground = false
    }

    private fun notification(text: String, deviceActive: Boolean): Notification {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val contentIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, "session")
            .setSmallIcon(R.drawable.ic_notification)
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
