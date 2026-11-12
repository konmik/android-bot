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
import androidx.core.net.toUri
import com.zoffl.mybot.R
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.AdbPairingPhase
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.PairingStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AdbPairingService(
    private val pairing: AdbPairing,
    private val setup: AndroidAdbSetup,
) : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        setup.start(applicationContext)
        pairing.open()
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Android debugging setup", NotificationManager.IMPORTANCE_HIGH)
        )
        startForeground(NOTIFICATION, notification(pairing.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        scope.launch {
            pairing.state.collect { status ->
                if (status.finished) stopSelf()
                else notifications.notify(NOTIFICATION, notification(status))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!pairing.state.value.started && intent?.action != START) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            START -> {
                pairing.start()
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
            CANCEL -> pairing.cancel(intent.data?.lastPathSegment)
            REPLY -> pairing.reply(intent.data?.lastPathSegment,
                RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)?.toString())
        }
        return START_NOT_STICKY
    }

    private fun notification(status: PairingStatus): Notification {
        fun actionIntent(action: String, mutable: Boolean): PendingIntent = PendingIntent.getService(
            this, 0, Intent(this, AdbPairingService::class.java).setAction(action)
                .setData("mybot-adb://setup/${status.replyToken}".toUri()),
            PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_adb)
            .setContentTitle("Pair Android debugging")
            .setContentText(status.message)
            .setStyle(Notification.BigTextStyle().bigText(status.message))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (status.phase == AdbPairingPhase.Waiting) {
            builder.addAction(Notification.Action.Builder(null, "Enter pairing code", actionIntent(REPLY, true))
                .addRemoteInput(RemoteInput.Builder(CODE).setLabel("Six-digit pairing code").build())
                .build())
        }
        builder.addAction(Notification.Action.Builder(null, "Cancel", actionIntent(CANCEL, false)).build())
        return builder.build()
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        pairing.close()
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
