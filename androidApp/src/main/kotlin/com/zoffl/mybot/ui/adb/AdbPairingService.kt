package com.zoffl.mybot.ui.adb

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.handleFailure

import com.zoffl.mybot.device.AdbConnection
import com.zoffl.mybot.device.AdbSetup
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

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
import com.zoffl.mybot.device.AdbDiscovery
import com.zoffl.mybot.R
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext

enum class AdbSetupStatusKind { Info, Progress, Success, Error }

data class PairingStatus(val message: String, val showOnScreen: Boolean = true, val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info)

class AdbPairingService(
    private val connection: AdbConnection,
    private val setup: AdbSetup,
    private val pairing: AdbPairingState,
    private val ioDispatcher: CoroutineDispatcher,
) : Service() {
    private enum class Phase { Waiting, Pairing, Connecting }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var attempt: Job? = null
    private var expiry: Job? = null
    private var phase = Phase.Waiting
    private var replyToken = UUID.randomUUID().toString()
    private var started = false
    private var generation = 0L

    override fun onCreate() {
        super.onCreate()
        setup.start(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Android debugging setup", NotificationManager.IMPORTANCE_HIGH)
        )
        pairing.update(PairingStatus("Open Wireless debugging and choose Pair device with pairing code.", showOnScreen = false))
        startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        generation = setup.state.value.setupGeneration
        scope.launch {
            setup.state.collect { if (it.setupGeneration != generation) stopSelf() }
        }
        scope.launch {
            connection.state.collect {
                if (it.connected && phase != Phase.Connecting) {
                    pairing.update(PairingStatus("Connected. Device control is ready.", kind = AdbSetupStatusKind.Success))
                    stopSelf()
                }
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
                if (started) replyToken = UUID.randomUUID().toString()
                started = true
                val previous = attempt
                previous?.cancel()
                expiry?.cancel()
                attempt = scope.launch {
                    previous?.join()
                    waitForCode("Open Wireless debugging and choose Pair device with pairing code.", showOnScreen = false)
                    startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                }
            }
            CANCEL -> if (intent.data?.lastPathSegment == replyToken) {
                pairing.update(PairingStatus("Pairing cancelled."))
                val previous = attempt
                previous?.cancel()
                expiry?.cancel()
                replyToken = UUID.randomUUID().toString()
                attempt = scope.launch {
                    previous?.join()
                    withContext(ioDispatcher) { setup.disconnect() }.handleFailure {
                        pairing.update(PairingStatus(it, kind = AdbSetupStatusKind.Error))
                    }
                    stopSelf()
                }
            }
            REPLY -> if (started && phase == Phase.Waiting && intent.data?.lastPathSegment == replyToken) {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)?.toString()
                replyToken = UUID.randomUUID().toString()
                if (!isValidPairingCode(code)) {
                    waitForCode("Enter the six-digit pairing code.", kind = AdbSetupStatusKind.Error)
                } else {
                    expiry?.cancel()
                    phase = Phase.Pairing
                    update("Pairing with this phone...", kind = AdbSetupStatusKind.Progress)
                    attempt = scope.launch {
                        val failure = runPairingAttempt(
                            pair = {
                                val endpoint = AdbDiscovery.endpoints(this@AdbPairingService, "_adb-tls-pairing._tcp.")
                                    .first { it is Result.Failure || it is Result.Success && it.value.isNotEmpty() }.getOrElse { return@runPairingAttempt Result.Failure(it) }.first()
                                setup.pair(endpoint.port, code!!)
                            },
                            connect = {
                                val endpoint = AdbDiscovery.endpoints(this@AdbPairingService, "_adb-tls-connect._tcp.")
                                    .first { it is Result.Failure || it is Result.Success && it.value.isNotEmpty() }.getOrElse { return@runPairingAttempt Result.Failure(it) }.first()
                                withContext(ioDispatcher) { setup.connect(endpoint.port) }
                            },
                            onPaired = {
                                phase = Phase.Connecting
                                update("Paired. Connecting automatically...", kind = AdbSetupStatusKind.Progress)
                            }
                        )
                        if (failure is Result.Success) {
                            pairing.update(PairingStatus("Connected. Device control is ready.", kind = AdbSetupStatusKind.Success))
                            stopSelf()
                        } else {
                            waitForCode((failure as Result.Failure).error.message, kind = AdbSetupStatusKind.Error)
                        }
                    }
                }
            }
            else -> if (!started) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun waitForCode(message: String, showOnScreen: Boolean = true, kind: AdbSetupStatusKind = AdbSetupStatusKind.Info) {
        phase = Phase.Waiting
        update(message, showOnScreen, kind)
        expiry?.cancel()
        expiry = scope.launch {
            delay(5.minutes)
            pairing.update(PairingStatus("Pairing timed out. Start setup again.", kind = AdbSetupStatusKind.Error))
            stopSelf()
        }
    }

    private fun update(message: String, showOnScreen: Boolean = true, kind: AdbSetupStatusKind = AdbSetupStatusKind.Info) {
        pairing.update(PairingStatus(message, showOnScreen, kind))
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
    }

    private fun notification(): Notification {
        fun actionIntent(action: String, mutable: Boolean): PendingIntent = PendingIntent.getService(
            this, 0, Intent(this, AdbPairingService::class.java).setAction(action)
                .setData("mybot-adb://setup/$replyToken".toUri()),
            PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_adb)
            .setContentTitle("Pair Android debugging")
            .setContentText(pairing.state.value.message)
            .setStyle(Notification.BigTextStyle().bigText(pairing.state.value.message))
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
        if (pairing.state.value.kind == AdbSetupStatusKind.Progress) pairing.update(PairingStatus("Pairing cancelled."))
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

        enum class PairingFailure(val message: String) {
            PairingTimeout("Pairing timed out. Keep the pairing code dialog open and enter its current code again."),
            PairingFailed("Pairing failed. The code may be wrong or expired. Open a new pairing code and try again."),
            ConnectionTimeout("Paired, but connection timed out. Check Wireless debugging is on, then start pairing again."),
            ConnectionFailed("Paired, but connection failed. Check Wireless debugging is on, then start pairing again.")
        }

        suspend fun runPairingAttempt(
            pair: suspend () -> Result<Unit, String>,
            connect: suspend () -> Result<Unit, String>,
            onPaired: () -> Unit,
            pairingTimeoutMillis: Long = 30_000,
            connectionTimeoutMillis: Long = 45_000
        ): Result<Unit, PairingFailure> {
            try {
                if (withTimeout(pairingTimeoutMillis.milliseconds) { pair() } is Result.Failure) return Result.Failure(PairingFailure.PairingFailed)
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return Result.Failure(PairingFailure.PairingTimeout)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return Result.Failure(PairingFailure.PairingFailed)
            }
            onPaired()
            try {
                if (withTimeout(connectionTimeoutMillis.milliseconds) { connect() } is Result.Failure) return Result.Failure(PairingFailure.ConnectionFailed)
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return Result.Failure(PairingFailure.ConnectionTimeout)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return Result.Failure(PairingFailure.ConnectionFailed)
            }
            return Result.Success(Unit)
        }

        fun isValidPairingCode(code: String?): Boolean = code != null && code.matches(Regex("[0-9]{6}"))
    }
}
