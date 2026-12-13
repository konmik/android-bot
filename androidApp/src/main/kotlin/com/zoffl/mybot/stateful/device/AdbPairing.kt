package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Update
import com.zoffl.mybot.util.getOrElse
import kotlin.uuid.Uuid
import kotlin.uuid.ExperimentalUuidApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalUuidApi::class)
class AdbPairing(
    private val connection: AdbConnection,
    private val setup: AndroidAdbSetup,
    private val timeout: AdbAuthorizationTimeout,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val mutableState = MutableStateFlow(PairingStatus(""))
    val state: StateFlow<PairingStatus> = mutableState.asStateFlow()
    private val update: Update<PairingStatus> = { mutableState.update(it) }

    suspend fun observeSession() {
        val sessionId = Uuid.random().toString()
        val setupState = setup.state.value
        val connectionState = connection.state.value
        val timeoutState = timeout.state.value
        update {
            presentation(
                PairingStatus(
                    waitingMessage(timeoutState.disabled),
                    showOnScreen = false,
                    sessionId = sessionId,
                    setupGeneration = setupState.setupGeneration,
                ),
                setupState,
                connectionState,
                timeoutState,
            )
        }
        coroutineScope {
            launch { timeout.observe() }
            combine(setup.state, connection.state, timeout.state) { setup, connection, timeout ->
                Triple(setup, connection, timeout)
            }.collect { (setup, connection, timeout) ->
                update {
                    if (this.sessionId == sessionId) presentation(this, setup, connection, timeout) else this
                }
            }
        }
    }

    suspend fun start() {
        val token = Uuid.random().toString()
        val generation = setup.state.value.setupGeneration
        val checking = PairingLifecycle.CheckingTimeout(token)
        update {
            copy(
                message = "Checking Android debugging setup...",
                showOnScreen = false,
                kind = AdbSetupStatusKind.Progress,
                lifecycle = checking,
                setupGeneration = generation,
            )
        }
        try {
            timeout.refresh()
        } catch (cancelled: CancellationException) {
            publish(checking, PairingLifecycle.Finished, "Pairing cancelled.")
            throw cancelled
        }
        val setupState = setup.state.value
        val connectionState = connection.state.value
        val timeoutState = timeout.state.value
        update {
            if (lifecycle === checking) presentation(
                copy(
                    message = waitingMessage(timeoutState.disabled),
                    kind = AdbSetupStatusKind.Info,
                    lifecycle = PairingLifecycle.Waiting(token),
                ),
                setupState,
                connectionState,
                timeoutState,
            ) else this
        }
    }

    fun cancel(replyToken: String?) {
        val current = state.value.lifecycle
        if (current !is PairingLifecycle.Active || current.replyToken != replyToken) return
        publish(current, PairingLifecycle.Finished, "Pairing cancelled.")
    }

    suspend fun pairAndConnect(replyToken: String?, code: String?) {
        val waiting = state.value.lifecycle as? PairingLifecycle.Waiting ?: return
        if (waiting.replyToken != replyToken) return
        val nextToken = Uuid.random().toString()
        if (code == null || !code.matches(Regex("[0-9]{6}"))) {
            publish(waiting, PairingLifecycle.Waiting(nextToken), "Enter the six-digit pairing code.", AdbSetupStatusKind.Error)
            return
        }
        val pairing = PairingLifecycle.Pairing(nextToken)
        val connecting = PairingLifecycle.Connecting(nextToken)
        if (!publish(waiting, pairing, "Pairing with this phone...", AdbSetupStatusKind.Progress)) return
        try {
            val paired = try {
                withTimeoutOrNull(30_000.milliseconds) {
                    val endpoint = setup.discoverEndpoint("_adb-tls-pairing._tcp.")
                        .getOrElse { return@withTimeoutOrNull Result.Failure(it) }
                    setup.pair(endpoint.port, code)
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                null
            }
            currentCoroutineContext().ensureActive()
            if (paired !is Result.Success) {
                val message = if (paired == null) "Pairing timed out. Keep the pairing code dialog open and enter its current code again."
                else "Pairing failed. The code may be wrong or expired. Open a new pairing code and try again."
                publish(pairing, PairingLifecycle.Waiting(nextToken), message, AdbSetupStatusKind.Error)
                return
            }
            if (!publish(pairing, connecting, "Paired. Connecting automatically...", AdbSetupStatusKind.Progress)) return
            val connected = try {
                withTimeoutOrNull(45_000.milliseconds) {
                    val endpoint = setup.discoverEndpoint("_adb-tls-connect._tcp.")
                        .getOrElse { return@withTimeoutOrNull Result.Failure(it) }
                    withContext(ioDispatcher) { setup.connect(endpoint.port) }
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                null
            }
            currentCoroutineContext().ensureActive()
            if (connected is Result.Success) {
                timeout.refresh()
                val setupState = setup.state.value
                val connectionState = connection.state.value
                val timeoutState = timeout.state.value
                update {
                    if (lifecycle === connecting) presentation(
                        copy(
                            message = DISABLE_TIMEOUT_MESSAGE,
                            kind = AdbSetupStatusKind.Info,
                            lifecycle = PairingLifecycle.DisablingTimeout(nextToken),
                        ),
                        setupState,
                        connectionState,
                        timeoutState,
                    ) else this
                }
            } else {
                val message = if (connected == null) "Paired, but connection timed out. Check Wireless debugging is on, then start pairing again."
                else "Paired, but connection failed. Check Wireless debugging is on, then start pairing again."
                publish(connecting, PairingLifecycle.Waiting(nextToken), message, AdbSetupStatusKind.Error)
            }
        } catch (cancelled: CancellationException) {
            val active = if (state.value.lifecycle === pairing) pairing else connecting
            publish(active, PairingLifecycle.Finished, "Pairing cancelled.")
            throw cancelled
        }
    }

    suspend fun expireWaitingSession(replyToken: String) {
        delay(5.minutes)
        update {
            when {
                (lifecycle as? PairingLifecycle.Waiting)?.replyToken == replyToken -> copy(
                    message = "Pairing timed out. Start setup again.",
                    showOnScreen = true,
                    kind = AdbSetupStatusKind.Error,
                    lifecycle = PairingLifecycle.Finished,
                )
                (lifecycle as? PairingLifecycle.DisablingTimeout)?.replyToken == replyToken -> copy(
                    message = "Authorization timeout is still enabled. Open Developer options to disable it.",
                    showOnScreen = true,
                    kind = AdbSetupStatusKind.Error,
                    lifecycle = PairingLifecycle.Finished,
                )
                else -> this
            }
        }
    }

    private fun waitingMessage(timeoutDisabled: Boolean): String =
        if (timeoutDisabled) "Open Wireless debugging and choose Pair device with pairing code."
        else "Turn on Disable adb authorization timeout and Wireless debugging, then choose Pair device with pairing code."

    private fun presentation(
        status: PairingStatus,
        setup: AdbSetupState,
        connection: AdbConnectionState,
        timeout: AdbAuthorizationTimeoutState,
    ): PairingStatus = with(status) {
        when {
            lifecycle is PairingLifecycle.Finished -> this
            setup.setupGeneration > setupGeneration -> copy(lifecycle = PairingLifecycle.Finished)
            lifecycle is PairingLifecycle.Ready || lifecycle is PairingLifecycle.CheckingTimeout || lifecycle is PairingLifecycle.Pairing || lifecycle is PairingLifecycle.Connecting -> this
            connection.connected && timeout.disabled -> copy(
                message = READY_MESSAGE,
                showOnScreen = true,
                kind = AdbSetupStatusKind.Success,
                lifecycle = PairingLifecycle.Finished,
            )
            connection.connected && lifecycle is PairingLifecycle.Waiting -> copy(
                message = DISABLE_TIMEOUT_MESSAGE,
                showOnScreen = true,
                kind = AdbSetupStatusKind.Info,
                lifecycle = PairingLifecycle.DisablingTimeout(lifecycle.replyToken),
            )
            !connection.connected && lifecycle is PairingLifecycle.DisablingTimeout -> copy(
                message = waitingMessage(timeout.disabled),
                showOnScreen = false,
                kind = AdbSetupStatusKind.Info,
                lifecycle = PairingLifecycle.Waiting(lifecycle.replyToken),
            )
            lifecycle is PairingLifecycle.Waiting && !showOnScreen -> copy(message = waitingMessage(timeout.disabled))
            else -> this
        }
    }

    private fun publish(expected: PairingLifecycle, next: PairingLifecycle, message: String, kind: AdbSetupStatusKind = AdbSetupStatusKind.Info): Boolean {
        update { if (lifecycle === expected) copy(message = message, showOnScreen = true, kind = kind, lifecycle = next) else this }
        return state.value.lifecycle === next
    }

    companion object {
        private const val DISABLE_TIMEOUT_MESSAGE = "Connected. Open Developer options and turn on Disable adb authorization timeout."
        private const val READY_MESSAGE = "Connected. Device control is ready."
    }
}

enum class AdbSetupStatusKind { Info, Progress, Success, Error }

sealed interface PairingLifecycle {
    data object Ready : PairingLifecycle
    sealed interface Active : PairingLifecycle
    data class CheckingTimeout(val replyToken: String) : Active
    data class Waiting(val replyToken: String) : Active
    data class Pairing(val replyToken: String) : Active
    data class Connecting(val replyToken: String) : Active
    data class DisablingTimeout(val replyToken: String) : Active
    data object Finished : PairingLifecycle
}

val PairingLifecycle.Active.replyToken: String
    get() = when (this) {
        is PairingLifecycle.CheckingTimeout -> replyToken
        is PairingLifecycle.Waiting -> replyToken
        is PairingLifecycle.Pairing -> replyToken
        is PairingLifecycle.Connecting -> replyToken
        is PairingLifecycle.DisablingTimeout -> replyToken
    }

data class PairingStatus(
    val message: String,
    val showOnScreen: Boolean = true,
    val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info,
    val lifecycle: PairingLifecycle = PairingLifecycle.Ready,
    val sessionId: String = "",
    val setupGeneration: Long = 0,
)
