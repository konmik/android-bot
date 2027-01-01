package com.zoffl.android.bot

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.zoffl.android.bot.crashlytics.CrashReporter
import com.zoffl.android.bot.crashlytics.CrashSource
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostRetentionId
import com.zoffl.android.bot.stateful.SessionNotification
import com.zoffl.android.bot.stateful.SessionNotificationTracker
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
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
    private val socketGateway: DeviceSocketGateway,
    private val notificationTracker: SessionNotificationTracker,
    private val dispatchers: AppDispatchers,
    private val crashReporter: CrashReporter,
) : Service() {
    companion object {
        const val RECOVER_DEVICE_CONTROL = "com.zoffl.android.bot.RECOVER_DEVICE_CONTROL"
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private var latestStartId = 0
    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("session", getString(R.string.session_channel_name, BuildConfig.APP_NAME), NotificationManager.IMPORTANCE_LOW)
        )
        launchLogged("Could not observe session notifications.") {
            notificationTracker.state.collect { notification ->
                when (notification) {
                    SessionNotification.Hidden -> hideForeground()
                    SessionNotification.Idle -> showForeground(R.string.session_idle, deviceActive = false)
                    is SessionNotification.Working -> showForeground(R.string.session_working, notification.deviceActive)
                }
            }
        }
        launchLogged("Could not start Android debugging setup.") {
            adbSetup.start()
        }
        launchLogged("Could not load virtual screen settings.", dispatchers.io) {
            virtualScreenSettings.ensureLoaded().handleFailure { log { it } }
        }
        launchLogged("Session host lifecycle failed.", dispatchers.io) {
            retainSocketAndHost()
        }
        launchLogged("Could not load provider sessions.") {
            providerSessions.load().handleFailure { log { it } }
        }
        launchLogged("Could not initialize screen credentials.") {
            credentials.initialize()
        }
    }

    private fun launchLogged(
        errorMessage: String,
        context: CoroutineContext = EmptyCoroutineContext,
        block: suspend () -> Unit,
    ) {
        scope.launch(context) {
            captureResult(errorMessage) { block() }.handleFailure { log { it } }
        }
    }

    private suspend fun retainSocketAndHost() {
        val socketRetention = retainSocketOrNull()
        try {
            retainHostUntilCancelled()
        } finally {
            releaseSocketIfRetained(socketRetention)
        }
    }

    private suspend fun retainSocketOrNull(): DeviceSocketRetentionId? =
        socketGateway.retain().getOrElse {
            log { it }
            null
        }

    private suspend fun releaseSocketIfRetained(retention: DeviceSocketRetentionId?) {
        if (retention == null) return
        withContext(NonCancellable) {
            captureResult("Could not release device socket.") { socketGateway.release(retention) }
                .handleFailure { log { it } }
        }
    }

    private suspend fun retainHostUntilCancelled() {
        val retention: HostRetentionId = host.retain().getOrElse {
            log { it }
            return
        }
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                try { session.unload().handleFailure { log { it } } }
                finally { host.release(retention) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        handleStopAction(intent)
        if (isRecoveryStart(intent)) return handleRecoveryStart(startId)
        return if (adbSetup.state.value.enabled) START_STICKY else START_NOT_STICKY
    }

    private fun isRecoveryStart(intent: Intent?): Boolean =
        intent == null || intent.action == RECOVER_DEVICE_CONTROL

    private fun handleStopAction(intent: Intent?) {
        if (intent?.action == "com.zoffl.android.bot.STOP_DEVICE_CONTROL") {
            launchLogged("Could not stop device control.") {
                deviceControl.stop()
            }
        }
    }

    private fun handleRecoveryStart(startId: Int): Int {
        val setupState = adbSetup.state.value
        if (setupState.started) return finishRecoveryStart(setupState.enabled, startId)
        launchLogged("Could not recover device control.") {
            val enabled = adbSetup.start()
            finishRecoveryStart(enabled, startId)
        }
        return START_STICKY
    }

    private fun finishRecoveryStart(enabled: Boolean, startId: Int): Int {
        if (shouldKeepRunningAfterRecovery(enabled, startId)) return START_STICKY
        hideForeground()
        stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun shouldKeepRunningAfterRecovery(enabled: Boolean, startId: Int): Boolean =
        enabled || startId != latestStartId || hasActiveWorkNotification()

    private fun hasActiveWorkNotification(): Boolean =
        notificationTracker.state.value is SessionNotification.Working

    override fun onBind(intent: Intent): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        hideForeground()
        super.onDestroy()
    }

    private fun showForeground(textResource: Int, deviceActive: Boolean) {
        val notification = buildForegroundNotification(getString(textResource), deviceActive)
        if (foreground) {
            captureResult("Could not update foreground notification.") {
                getSystemService(NotificationManager::class.java).notify(1, notification)
            }.handleFailure { log { it } }
        } else {
            try {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                foreground = true
            } catch (error: ForegroundServiceStartNotAllowedException) {
                log(throwable = error) { "Could not start foreground notification." }
                scope.launch { crashReporter.record(CrashSource.SessionForegroundStart, error).handleFailure { log { it } } }
            }
        }
    }

    private fun hideForeground() {
        if (!foreground) return
        captureResult("Could not stop foreground notification.") {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }.handleFailure { log { it } }
        foreground = false
    }

    private fun buildForegroundNotification(text: String, deviceActive: Boolean): Notification {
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
                this, 1, Intent(this, SessionService::class.java).setAction("com.zoffl.android.bot.STOP_DEVICE_CONTROL"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, getString(R.string.device_control_stop), stop).build())
        }
        return builder.build()
    }
}
