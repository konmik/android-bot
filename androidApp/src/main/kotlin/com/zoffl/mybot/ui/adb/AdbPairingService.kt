package com.zoffl.mybot.ui.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.provider.Settings
import com.zoffl.mybot.device.AdbDiscovery
import com.zoffl.mybot.device.HiddenApps
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class AdbPairingService : Service() {
    private enum class Phase { Waiting, Pairing, Connecting }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val endpoints = MutableStateFlow<List<AdbDiscovery.Endpoint>>(emptyList())
    private var phase = Phase.Waiting
    private var replyToken = UUID.randomUUID().toString()
    private var started = false
    private var generation = 0L

    override fun onCreate() {
        super.onCreate()
        HiddenApps.start(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Android debugging setup", NotificationManager.IMPORTANCE_HIGH)
        )
        mutableStatus.value = "Open Wireless debugging and choose Pair device with pairing code."
        startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        generation = HiddenApps.setupGeneration.value
        scope.launch {
            HiddenApps.setupGeneration.collect { if (it != generation) stopSelf() }
        }
        scope.launch {
            delay(300_000)
            mutableStatus.value = "Pairing timed out. Start setup again."
            if (phase == Phase.Connecting) HiddenApps.disconnect()
            stopSelf()
        }
        scope.launch {
            HiddenApps.connected.collect {
                if (it) {
                    mutableStatus.value = "Connected. Device control is ready."
                    stopSelf()
                }
            }
        }
        scope.launch {
            try {
                AdbDiscovery.endpoints(this@AdbPairingService, "_adb-tls-pairing._tcp.").collect { endpoints.value = it }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                mutableStatus.value = "Wireless debugging discovery failed. Start setup again."
                stopSelf()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!started && intent?.action != START) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            START -> {
                started = true
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
            CANCEL -> if (intent.data?.lastPathSegment == replyToken) {
                mutableStatus.value = "Pairing cancelled."
                scope.launch {
                    HiddenApps.disconnect()
                    stopSelf()
                }
            }
            REPLY -> if (started && phase == Phase.Waiting && intent.data?.lastPathSegment == replyToken) {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)?.toString()
                replyToken = UUID.randomUUID().toString()
                if (!isValidPairingCode(code)) {
                    update("Enter the six-digit pairing code.")
                } else {
                    phase = Phase.Pairing
                    update("Pairing with this phone...")
                    scope.launch {
                        try {
                            val endpoint = withTimeout(30_000) { endpoints.first { it.isNotEmpty() }.first() }
                            HiddenApps.pair(endpoint.port, checkNotNull(code))
                            phase = Phase.Connecting
                            update("Paired. Connecting automatically...")
                            HiddenApps.enableAutoConnect(generation)
                        } catch (_: TimeoutCancellationException) { retry() }
                        catch (error: CancellationException) { throw error }
                        catch (_: Exception) { retry() }
                    }
                }
            }
            else -> if (!started) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun retry() {
        phase = Phase.Waiting
        replyToken = UUID.randomUUID().toString()
        update("Pairing failed. Open a pairing code and enter its six digits again.")
    }

    private fun update(message: String) {
        mutableStatus.value = message
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
    }

    private fun notification(): Notification {
        fun actionIntent(action: String, mutable: Boolean): PendingIntent = PendingIntent.getService(
            this, 0, Intent(this, AdbPairingService::class.java).setAction(action)
                .setData(Uri.parse("mybot-adb://setup/$replyToken")),
            PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Pair Android debugging")
            .setContentText(mutableStatus.value)
            .setStyle(Notification.BigTextStyle().bigText(mutableStatus.value))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (phase == Phase.Waiting) {
            builder.addAction(Notification.Action.Builder(null, "Pair", actionIntent(REPLY, true))
                .addRemoteInput(RemoteInput.Builder(CODE).setLabel("Six-digit pairing code").build())
                .build())
        }
        builder.addAction(Notification.Action.Builder(null, "Cancel", actionIntent(CANCEL, false)).build())
        return builder.build()
    }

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
        private val mutableStatus = MutableStateFlow("")
        val status = mutableStatus.asStateFlow()

        fun isValidPairingCode(code: String?): Boolean = code != null && code.matches(Regex("[0-9]{6}"))
    }
}
