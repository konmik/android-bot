package com.zoffl.mybot.stateful.device

import android.util.Log
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.stateful
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class AdbSetupStatusKind { Info, Progress, Success, Error }

sealed interface PairingStatus {
    data class Ready(
        val message: String = "",
        val showOnScreen: Boolean = true,
        val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info,
    ) : PairingStatus

    sealed interface Active : PairingStatus

    data class CheckingTimeout(
        val replyToken: String,
        val message: String,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
        val setupGeneration: Long = 0L,
    ) : Active

    data class Waiting(
        val replyToken: String,
        val message: String,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
        val setupGeneration: Long = 0L,
    ) : Active

    data class Pairing(
        val replyToken: String,
        val message: String,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
        val setupGeneration: Long = 0L,
    ) : Active

    data class Connecting(
        val replyToken: String,
        val message: String,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
        val setupGeneration: Long = 0L,
    ) : Active

    data class DisablingTimeout(
        val replyToken: String,
        val message: String,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
        val setupGeneration: Long = 0L,
    ) : Active

    data class Finished(
        val message: String,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
    ) : PairingStatus
}

val PairingStatus.message: String
    get() = when (this) {
        is PairingStatus.Ready -> message
        is PairingStatus.CheckingTimeout -> message
        is PairingStatus.Waiting -> message
        is PairingStatus.Pairing -> message
        is PairingStatus.Connecting -> message
        is PairingStatus.DisablingTimeout -> message
        is PairingStatus.Finished -> message
    }

val PairingStatus.showOnScreen: Boolean
    get() = when (this) {
        is PairingStatus.Ready -> showOnScreen
        is PairingStatus.CheckingTimeout -> showOnScreen
        is PairingStatus.Waiting -> showOnScreen
        is PairingStatus.Pairing -> showOnScreen
        is PairingStatus.Connecting -> showOnScreen
        is PairingStatus.DisablingTimeout -> showOnScreen
        is PairingStatus.Finished -> showOnScreen
    }

val PairingStatus.kind: AdbSetupStatusKind
    get() = when (this) {
        is PairingStatus.Ready -> kind
        is PairingStatus.CheckingTimeout -> kind
        is PairingStatus.Waiting -> kind
        is PairingStatus.Pairing -> kind
        is PairingStatus.Connecting -> kind
        is PairingStatus.DisablingTimeout -> kind
        is PairingStatus.Finished -> kind
    }

val PairingStatus.Active.replyToken: String
    get() = when (this) {
        is PairingStatus.CheckingTimeout -> replyToken
        is PairingStatus.Waiting -> replyToken
        is PairingStatus.Pairing -> replyToken
        is PairingStatus.Connecting -> replyToken
        is PairingStatus.DisablingTimeout -> replyToken
    }

val PairingStatus.Active.setupGeneration: Long
    get() = when (this) {
        is PairingStatus.CheckingTimeout -> setupGeneration
        is PairingStatus.Waiting -> setupGeneration
        is PairingStatus.Pairing -> setupGeneration
        is PairingStatus.Connecting -> setupGeneration
        is PairingStatus.DisablingTimeout -> setupGeneration
    }

@OptIn(ExperimentalUuidApi::class)
class AdbPairing(
    private val connection: AdbConnection,
    private val setup: AndroidAdbSetup,
    private val timeout: AdbAuthorizationTimeout,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val stateful: Stateful<PairingStatus> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = project(PairingStatus.Ready(), setup.state.value, connection.state.value, timeout.state.value),
        reduce = { (setupState, connState, timeoutState) -> project(this, setupState, connState, timeoutState) },
        combined = combine(setup.state, connection.state, timeout.state, ::Triple),
    )
    val state: StateFlow<PairingStatus> = stateful.state

    init {
        timeout.startObserving()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            state.map { status ->
                when (status) {
                    is PairingStatus.Waiting -> status.replyToken to true
                    is PairingStatus.DisablingTimeout -> status.replyToken to false
                    else -> null
                }
            }.distinctUntilChanged().collectLatest { entry ->
                if (entry == null) return@collectLatest
                val (token, waiting) = entry
                delay(5.minutes)
                updateStatus { status ->
                    val matches = status is PairingStatus.Active && status.replyToken == token &&
                        (if (waiting) status is PairingStatus.Waiting else status is PairingStatus.DisablingTimeout || status is PairingStatus.Waiting)
                    if (!matches) status
                    else PairingStatus.Finished(
                        message = if (waiting) "Pairing timed out. Start setup again." else "Authorization timeout is still enabled. Open Developer options to disable it.",
                        showOnScreen = true,
                        kind = AdbSetupStatusKind.Error,
                    )
                }
            }
        }
    }

    fun prepareAttempt(): String {
        val token = Uuid.random().toString()
        val generation = setup.state.value.setupGeneration
        updateStatus {
            PairingStatus.CheckingTimeout(token, "Checking Android debugging setup...", false, AdbSetupStatusKind.Progress, generation)
        }
        return token
    }

    suspend fun start(): Boolean {
        val token = (state.value as? PairingStatus.CheckingTimeout)?.replyToken ?: prepareAttempt()
        try {
            timeout.refresh()
        } catch (cancelled: CancellationException) {
            finishIfActive(token, "Pairing cancelled.")
            throw cancelled
        }
        val disabled = timeout.state.value.disabled
        updateStatus { status ->
            if (status is PairingStatus.CheckingTimeout && status.replyToken == token) {
                PairingStatus.Waiting(token, waitingMessage(disabled), false, AdbSetupStatusKind.Info, status.setupGeneration)
            } else status
        }
        return state.value !is PairingStatus.Finished
    }

    fun cancel(replyToken: String?) {
        if (replyToken == null) return
        updateStatus { status ->
            if (status is PairingStatus.Active && status.replyToken == replyToken) {
                PairingStatus.Finished("Pairing cancelled.", true, AdbSetupStatusKind.Info)
            } else status
        }
    }

    suspend fun pairAndConnect(replyToken: String?, code: String?) {
        if (replyToken == null) return
        val nextToken = Uuid.random().toString()
        if (code == null || !code.matches(Regex("[0-9]{6}"))) {
            transition(replyToken, PairingStatus.Waiting(nextToken, "Enter the six-digit pairing code.", true, AdbSetupStatusKind.Error))
            return
        }
        if (!transition(replyToken, PairingStatus.Pairing(nextToken, "Pairing with this phone...", true, AdbSetupStatusKind.Progress))) return
        try {
            val paired = try {
                withTimeoutOrNull(30_000.milliseconds) {
                    val endpoint = setup.discoverEndpoint("_adb-tls-pairing._tcp.").getOrElse { return@withTimeoutOrNull Result.Failure(it) }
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
                transition(nextToken, PairingStatus.Waiting(nextToken, message, true, AdbSetupStatusKind.Error))
                return
            }
            if (!transition(nextToken, PairingStatus.Connecting(nextToken, "Paired. Connecting automatically...", true, AdbSetupStatusKind.Progress))) return
            val connected = try {
                withTimeoutOrNull(45_000.milliseconds) {
                    val endpoint = setup.discoverEndpoint("_adb-tls-connect._tcp.").getOrElse { return@withTimeoutOrNull Result.Failure(it) }
                    withContext(dispatchers.io) { setup.connect(endpoint.port) }
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                null
            }
            currentCoroutineContext().ensureActive()
            if (connected is Result.Success) {
                timeout.refresh()
                transition(nextToken, PairingStatus.DisablingTimeout(nextToken, DISABLE_TIMEOUT_MESSAGE, true, AdbSetupStatusKind.Info))
            } else {
                val message = if (connected == null) "Paired, but connection timed out. Check Wireless debugging is on, then start pairing again."
                else "Paired, but connection failed. Check Wireless debugging is on, then start pairing again."
                transition(nextToken, PairingStatus.Waiting(nextToken, message, true, AdbSetupStatusKind.Error))
            }
        } catch (cancelled: CancellationException) {
            finishIfActive(nextToken, "Pairing cancelled.")
            throw cancelled
        }
    }

    private fun updateStatus(transform: (PairingStatus) -> PairingStatus) {
        val setupState = setup.state.value
        val connState = connection.state.value
        val timeoutState = timeout.state.value
        stateful.update { project(transform(this), setupState, connState, timeoutState) }
    }

    private fun finishIfActive(token: String, message: String) {
        updateStatus { status ->
            if (status is PairingStatus.Active && status.replyToken == token) {
                PairingStatus.Finished(message, true, AdbSetupStatusKind.Info)
            } else status
        }
    }

    private fun transition(expectedToken: String, next: PairingStatus): Boolean {
        updateStatus { status ->
            if (status is PairingStatus.Active && status.replyToken == expectedToken) {
                withGeneration(next, status.setupGeneration)
            } else {
                status
            }
        }
        val current = state.value
        return current is PairingStatus.Active && next is PairingStatus.Active &&
            current::class == next::class && current.replyToken == next.replyToken
    }

    private fun withGeneration(status: PairingStatus, generation: Long): PairingStatus = when (status) {
        is PairingStatus.CheckingTimeout -> status.copy(setupGeneration = generation)
        is PairingStatus.Waiting -> status.copy(setupGeneration = generation)
        is PairingStatus.Pairing -> status.copy(setupGeneration = generation)
        is PairingStatus.Connecting -> status.copy(setupGeneration = generation)
        is PairingStatus.DisablingTimeout -> status.copy(setupGeneration = generation)
        is PairingStatus.Ready, is PairingStatus.Finished -> status
    }

    private fun waitingMessage(timeoutDisabled: Boolean): String =
        if (timeoutDisabled) "Open Wireless debugging and choose Pair device with pairing code."
        else "Turn on Disable adb authorization timeout and Wireless debugging, then choose Pair device with pairing code."

    private fun project(
        status: PairingStatus,
        setup: AdbSetupState,
        connection: AdbConnectionState,
        timeout: AdbAuthorizationTimeoutState,
    ): PairingStatus {
        val connected = connection is AdbConnectionState.Connected
        return when {
            status is PairingStatus.Finished -> status
            status is PairingStatus.Active && setup.setupGeneration > status.setupGeneration ->
                PairingStatus.Finished(status.message, status.showOnScreen, status.kind)
            status is PairingStatus.Ready || status is PairingStatus.CheckingTimeout || status is PairingStatus.Pairing || status is PairingStatus.Connecting -> status
            connected && timeout.disabled -> PairingStatus.Finished(READY_MESSAGE, true, AdbSetupStatusKind.Success)
            connected && status is PairingStatus.Waiting -> PairingStatus.DisablingTimeout(status.replyToken, DISABLE_TIMEOUT_MESSAGE, true, AdbSetupStatusKind.Info, status.setupGeneration)
            !connected && status is PairingStatus.DisablingTimeout -> PairingStatus.Waiting(status.replyToken, waitingMessage(timeout.disabled), false, AdbSetupStatusKind.Info, status.setupGeneration)
            status is PairingStatus.Waiting && !status.showOnScreen -> status.copy(message = waitingMessage(timeout.disabled))
            else -> status
        }
    }

    companion object {
        private const val DISABLE_TIMEOUT_MESSAGE = "Connected. Open Developer options and turn on Disable adb authorization timeout."
        private const val READY_MESSAGE = "Connected. Device control is ready."
    }
}
