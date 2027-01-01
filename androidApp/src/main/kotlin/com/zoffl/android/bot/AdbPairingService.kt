package com.zoffl.android.bot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.provider.Settings
import androidx.core.net.toUri
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.SetupAppEvent
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import com.zoffl.android.bot.stateful.device.AdbPairing
import com.zoffl.android.bot.stateful.device.AdbSetupStatusKind
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.PairingStatus
import com.zoffl.android.bot.stateful.device.messageRes
import com.zoffl.android.bot.stateful.device.replyToken
import com.zoffl.android.bot.util.AppDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.launch

class AdbPairingService(
    private val pairing: AdbPairing,
    private val setup: AndroidAdbSetup,
    dispatchers: AppDispatchers,
    private val analytics: AppAnalytics,
) : Service() {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.main)
    private var attempt: Job? = null

    override fun onCreate() {
        super.onCreate()
        scope.launch { setup.start() }
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.adb_pairing_channel_name), NotificationManager.IMPORTANCE_HIGH)
        )
        startForeground(NOTIFICATION, notification(pairing.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        scope.launch {
            pairing.state.dropWhile { it is PairingStatus.Ready || it is PairingStatus.Finished }.collect { status ->
                handlePairingStatus(status, notifications)
            }
        }
    }

    private suspend fun handlePairingStatus(status: PairingStatus, notifications: NotificationManager) {
        if (status is PairingStatus.Finished) {
            if (status.kind == AdbSetupStatusKind.Success) {
                analytics.log(SetupAppEvent.DeviceControlSetupCompleted).handleFailure { log { it } }
            }
            stopSelf()
        } else {
            notifications.notify(NOTIFICATION, notification(status))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = pairing.state.value
        if (shouldStopWithoutStart(current, intent)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent != null) handleAction(intent, current)
        return START_NOT_STICKY
    }

    private fun shouldStopWithoutStart(current: PairingStatus, intent: Intent?): Boolean =
        (current is PairingStatus.Ready || current is PairingStatus.Finished) && intent?.action != START

    private fun handleAction(intent: Intent, current: PairingStatus) {
        when (intent.action) {
            START -> startPairing()
            CANCEL -> cancelPairing(current, intent)
            REPLY -> submitPairingReply(intent, current)
        }
    }

    private fun startPairing() {
        val previous = attempt
        val token = pairing.prepareAttempt()
        attempt = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runStartPairing(previous, token)
        }
    }

    private suspend fun runStartPairing(previous: Job?, token: String) {
        previous?.cancelAndJoin()
        if (pairing.start(token)) startActivity(developerOptionsIntent())
    }

    private fun cancelPairing(current: PairingStatus, intent: Intent) {
        val replyToken = replyToken(intent)
        if (current !is PairingStatus.Active || replyToken != current.replyToken) return
        attempt?.cancel()
        attempt = null
        pairing.cancel(replyToken)
    }

    private fun submitPairingReply(intent: Intent, current: PairingStatus) {
        val replyToken = replyToken(intent)
        if (current !is PairingStatus.Waiting || replyToken != current.replyToken) return
        val previous = attempt
        val code = extractPairingCode(intent)
        attempt = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runPairingReply(previous, replyToken, code)
        }
    }

    private suspend fun runPairingReply(previous: Job?, replyToken: String, code: String?) {
        previous?.cancelAndJoin()
        pairing.pairAndConnect(replyToken, code)
    }

    private fun replyToken(intent: Intent): String? = intent.data?.lastPathSegment

    private fun extractPairingCode(intent: Intent): String? =
        RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)?.toString()

    private fun notificationReplyToken(status: PairingStatus): String =
        if (status is PairingStatus.Active) status.replyToken else ""

    private fun serviceActionIntent(action: String, replyToken: String, mutable: Boolean): PendingIntent {
        val flag = if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        val intent = Intent(this, AdbPairingService::class.java)
            .setAction(action)
            .setData("com.zoffl.android.bot.adb://setup/$replyToken".toUri())
        return PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or flag)
    }

    private fun statusNotificationAction(status: PairingStatus, replyToken: String): Notification.Action? {
        if (status is PairingStatus.Waiting) {
            return Notification.Action.Builder(null, getString(R.string.adb_pairing_action_enter_code), serviceActionIntent(REPLY, replyToken, true))
                .addRemoteInput(RemoteInput.Builder(CODE).setLabel(getString(R.string.adb_pairing_input_label)).build())
                .build()
        }
        return timeoutNotificationAction(status)
    }

    private fun timeoutNotificationAction(status: PairingStatus): Notification.Action? {
        if (status !is PairingStatus.DisablingTimeout) return null
        val settingsIntent = PendingIntent.getActivity(this, 1, developerOptionsIntent(), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(null, getString(R.string.adb_setup_open_developer_options), settingsIntent).build()
    }

    private fun notification(status: PairingStatus): Notification {
        val replyToken = notificationReplyToken(status)
        val message = status.messageRes?.let(::getString).orEmpty()
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.adb_pairing_notification_title))
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        val extraAction = statusNotificationAction(status, replyToken)
        if (extraAction != null) builder.addAction(extraAction)
        builder.addAction(Notification.Action.Builder(null, getString(R.string.common_cancel), serviceActionIntent(CANCEL, replyToken, false)).build())
        return builder.build()
    }

    private fun developerOptionsIntent(): Intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    override fun onBind(intent: Intent): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val START = "com.zoffl.android.bot.adb.START"
        const val REPLY = "com.zoffl.android.bot.adb.REPLY"
        const val CANCEL = "com.zoffl.android.bot.adb.CANCEL"
        const val CODE = "pairing_code"
        private const val CHANNEL = "adb_pairing"
        private const val NOTIFICATION = 3
    }
}
