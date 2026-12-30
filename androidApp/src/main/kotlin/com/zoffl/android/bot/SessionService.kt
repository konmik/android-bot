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
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostRetentionId
import com.zoffl.android.bot.service.SessionNotification
import com.zoffl.android.bot.service.SessionNotificationTracker
import com.zoffl.android.bot.stateful.device.DeviceSocketServer
import com.zoffl.android.bot.stateful.AppVisibility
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
    visibility: AppVisibility,
    private val crashReporter: CrashReporter,
) : Service() {
    companion object {
        const val RECOVER_DEVICE_CONTROL = "com.zoffl.android.bot.RECOVER_DEVICE_CONTROL"
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val notificationTracker = SessionNotificationTracker(
        scope,
        session,
        providerSessions,
        deviceControl,
        visibility,
    )
    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("session", getString(R.string.session_channel_name, BuildConfig.APP_NAME), NotificationManager.IMPORTANCE_LOW)
        )
        if (adbSetup.state.value.enabled) showForeground(R.string.session_idle, false)
        launchLogged("Could not start Android debugging setup.") {
            withContext(dispatchers.io) { adbSetup.start() }
        }
        launchLogged("Could not load virtual screen settings.", dispatchers.io) {
            virtualScreenSettings.ensureLoaded().handleFailure { log { it } }
        }
        launchLogged("Session host lifecycle failed.", dispatchers.io) {
            runHostLifecycle()
        }
        launchLogged("Could not load provider sessions.") {
            providerSessions.load().handleFailure { log { it } }
        }
        launchLogged("Could not initialize screen credentials.") {
            credentials.initialize()
        }
        launchLogged("Could not observe Android debugging state.") {
            adbSetup.state.map { it.enabled }.distinctUntilChanged().drop(1).collect {
                startService(Intent(this@SessionService, SessionService::class.java))
            }
        }
        launchLogged("Could not observe session notifications.") {
            notificationTracker.state.collect(::applyNotification)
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

    private suspend fun runHostLifecycle() {
        socketServer.start().handleFailure { log { it } }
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

    private fun applyNotification(notification: SessionNotification) {
        when (notification) {
            is SessionNotification.Hidden -> hideForeground()
            is SessionNotification.Visible -> showForeground(notification.textResource, notification.deviceActive)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        handleStopAction(intent)
        if (intent == null || intent.action == RECOVER_DEVICE_CONTROL) return handleRecoveryStart(startId)
        return if (adbSetup.state.value.enabled) START_STICKY else START_NOT_STICKY
    }

    private fun handleStopAction(intent: Intent?) {
        if (intent?.action == "com.zoffl.android.bot.STOP_DEVICE_CONTROL") {
            launchLogged("Could not stop device control.") {
                deviceControl.stop()
            }
        }
    }

    private fun handleRecoveryStart(startId: Int): Int {
        val setup = adbSetup.state.value
        if (setup.started) return finishRecoveryStart(setup.enabled, startId)
        launchLogged("Could not recover device control.") {
            val enabled = withContext(dispatchers.io) { adbSetup.start() }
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
        scope.cancel()
        hideForeground()
        super.onDestroy()
    }

    private fun showForeground(textResource: Int, deviceActive: Boolean) {
        val notification = notification(getString(textResource), deviceActive)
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
                crashReporter.record(CrashSource.SessionForegroundStart, error).handleFailure { log { it } }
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
                this, 1, Intent(this, SessionService::class.java).setAction("com.zoffl.android.bot.STOP_DEVICE_CONTROL"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, getString(R.string.device_control_stop), stop).build())
        }
        return builder.build()
    }
}
