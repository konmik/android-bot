package com.zoffl.mybot.service.adb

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
import android.util.Log
import androidx.core.net.toUri
import com.zoffl.mybot.R
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.stateful.device.message
import com.zoffl.mybot.stateful.device.replyToken
import com.zoffl.mybot.util.AppDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch

class AdbPairingService(
    private val pairing: AdbPairing,
    private val setup: AndroidAdbSetup,
    dispatchers: AppDispatchers,
) : Service() {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private var attempt: Job? = null

    override fun onCreate() {
        super.onCreate()
        scope.launch { setup.start() }
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Android debugging setup", NotificationManager.IMPORTANCE_HIGH)
        )
        startForeground(NOTIFICATION, notification(pairing.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        scope.launch {
            pairing.state.collect { status ->
                if (status is PairingStatus.Finished) stopSelf()
                else notifications.notify(NOTIFICATION, notification(status))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = pairing.state.value
        if (current is PairingStatus.Ready && intent?.action != START) {
            stopSelf()
            return START_NOT_STICKY
        }
        val replyToken = intent?.data?.lastPathSegment
        when (intent?.action) {
            START -> {
                val previous = attempt
                pairing.prepareAttempt()
                attempt = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    previous?.cancelAndJoin()
                    if (pairing.start()) startActivity(developerOptionsIntent())
                }
            }
            CANCEL -> if (current is PairingStatus.Active && replyToken == current.replyToken) {
                attempt?.cancel()
                attempt = null
                pairing.cancel(replyToken)
            }
            REPLY -> if (current is PairingStatus.Waiting && replyToken == current.replyToken) {
                val previous = attempt
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)?.toString()
                attempt = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    previous?.cancelAndJoin()
                    pairing.pairAndConnect(replyToken, code)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(status: PairingStatus): Notification {
        val replyToken = (status as? PairingStatus.Active)?.replyToken.orEmpty()
        fun actionIntent(action: String, mutable: Boolean): PendingIntent = PendingIntent.getService(
            this, 0, Intent(this, AdbPairingService::class.java).setAction(action).setData("mybot-adb://setup/$replyToken".toUri()),
            PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Pair Android debugging")
            .setContentText(status.message)
            .setStyle(Notification.BigTextStyle().bigText(status.message))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        when (status) {
            is PairingStatus.Waiting -> builder.addAction(
                Notification.Action.Builder(null, "Enter pairing code", actionIntent(REPLY, true))
                    .addRemoteInput(RemoteInput.Builder(CODE).setLabel("Six-digit pairing code").build())
                    .build()
            )
            is PairingStatus.DisablingTimeout -> {
                val settingsIntent = PendingIntent.getActivity(this, 1, developerOptionsIntent(), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                builder.addAction(Notification.Action.Builder(null, "Open Developer options", settingsIntent).build())
            }
            else -> Unit
        }
        builder.addAction(Notification.Action.Builder(null, "Cancel", actionIntent(CANCEL, false)).build())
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
        const val START = "com.zoffl.mybot.adb.START"
        const val REPLY = "com.zoffl.mybot.adb.REPLY"
        const val CANCEL = "com.zoffl.mybot.adb.CANCEL"
        const val CODE = "pairing_code"
        private const val CHANNEL = "adb_pairing"
        private const val NOTIFICATION = 3
    }
}
