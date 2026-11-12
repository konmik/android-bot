package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.utils.component.StatefulState
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class AdbPairing(
    private val connection: AdbConnection,
    private val setup: AndroidAdbSetup,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val stateful = StatefulState(PairingStatus(""))
    val state = stateful.state
    private val update = stateful.update

    private lateinit var scope: CoroutineScope
    private var attempt: Job? = null
    private var expiry: Job? = null

    fun open() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        attempt = null
        expiry = null
        val replyToken = UUID.randomUUID().toString()
        update { PairingStatus("Open Wireless debugging and choose Pair device with pairing code.", showOnScreen = false, replyToken = replyToken) }
        val generation = setup.state.value.setupGeneration
        scope.launch {
            setup.state.collect {
                if (it.setupGeneration != generation) update { copy(finished = true) }
            }
        }
        scope.launch {
            connection.state.collect {
                if (it.connected && state.value.phase != AdbPairingPhase.Connecting) {
                    publish("Connected. Device control is ready.", kind = AdbSetupStatusKind.Success, finished = true)
                }
            }
        }
    }

    fun start() {
        val replyToken = UUID.randomUUID().toString()
        update { copy(started = true, replyToken = replyToken) }
        val previous = attempt
        previous?.cancel()
        expiry?.cancel()
        attempt = scope.launch {
            previous?.join()
            waitForCode("Open Wireless debugging and choose Pair device with pairing code.", showOnScreen = false)
        }
    }

    fun cancel(replyToken: String?) {
        if (replyToken != state.value.replyToken) return
        publish("Pairing cancelled.")
        val previous = attempt
        previous?.cancel()
        expiry?.cancel()
        val nextToken = UUID.randomUUID().toString()
        update { copy(replyToken = nextToken) }
        attempt = scope.launch {
            previous?.join()
            withContext(ioDispatcher) { setup.disconnect() }.handleFailure {
                publish(it, kind = AdbSetupStatusKind.Error)
            }
            update { copy(finished = true) }
        }
    }

    fun reply(replyToken: String?, code: String?) {
        val current = state.value
        if (!current.started || current.phase != AdbPairingPhase.Waiting || replyToken != current.replyToken) return
        val nextToken = UUID.randomUUID().toString()
        update { copy(replyToken = nextToken) }
        if (!isValidPairingCode(code)) {
            waitForCode("Enter the six-digit pairing code.", kind = AdbSetupStatusKind.Error)
            return
        }
        expiry?.cancel()
        update { copy(phase = AdbPairingPhase.Pairing) }
        publish("Pairing with this phone...", kind = AdbSetupStatusKind.Progress)
        attempt = scope.launch {
            val failure = runPairingAttempt(
                pair = {
                    val endpoint = setup.discoverEndpoint("_adb-tls-pairing._tcp.")
                        .getOrElse { return@runPairingAttempt Result.Failure(it) }
                    setup.pair(endpoint.port, code!!)
                },
                connect = {
                    val endpoint = setup.discoverEndpoint("_adb-tls-connect._tcp.")
                        .getOrElse { return@runPairingAttempt Result.Failure(it) }
                    withContext(ioDispatcher) { setup.connect(endpoint.port) }
                },
                onPaired = {
                    update { copy(phase = AdbPairingPhase.Connecting) }
                    publish("Paired. Connecting automatically...", kind = AdbSetupStatusKind.Progress)
                }
            )
            if (failure is Result.Success) {
                publish("Connected. Device control is ready.", kind = AdbSetupStatusKind.Success, finished = true)
            } else {
                waitForCode((failure as Result.Failure).error.message, kind = AdbSetupStatusKind.Error)
            }
        }
    }

    private fun waitForCode(message: String, showOnScreen: Boolean = true, kind: AdbSetupStatusKind = AdbSetupStatusKind.Info) {
        update { copy(phase = AdbPairingPhase.Waiting) }
        publish(message, showOnScreen, kind)
        expiry?.cancel()
        expiry = scope.launch {
            delay(5.minutes)
            publish("Pairing timed out. Start setup again.", kind = AdbSetupStatusKind.Error, finished = true)
        }
    }

    private fun publish(message: String, showOnScreen: Boolean = true, kind: AdbSetupStatusKind = AdbSetupStatusKind.Info, finished: Boolean = false) {
        update { copy(message = message, showOnScreen = showOnScreen, kind = kind, finished = finished) }
    }

    fun close() {
        scope.cancel()
        if (state.value.kind == AdbSetupStatusKind.Progress) publish("Pairing cancelled.")
    }

    companion object {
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
            }
            onPaired()
            try {
                if (withTimeout(connectionTimeoutMillis.milliseconds) { connect() } is Result.Failure) return Result.Failure(PairingFailure.ConnectionFailed)
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return Result.Failure(PairingFailure.ConnectionTimeout)
            }
            return Result.Success(Unit)
        }

        fun isValidPairingCode(code: String?): Boolean = code != null && code.matches(Regex("[0-9]{6}"))
    }
}

enum class AdbSetupStatusKind { Info, Progress, Success, Error }

enum class AdbPairingPhase { Waiting, Pairing, Connecting }

data class PairingStatus(
    val message: String,
    val showOnScreen: Boolean = true,
    val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info,
    val phase: AdbPairingPhase = AdbPairingPhase.Waiting,
    val replyToken: String = "",
    val started: Boolean = false,
    val finished: Boolean = false,
)
