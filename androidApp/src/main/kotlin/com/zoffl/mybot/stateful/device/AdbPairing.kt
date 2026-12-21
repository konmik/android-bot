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

private data class PairingStatusDetails(
    val message: String,
    val showOnScreen: Boolean,
    val kind: AdbSetupStatusKind,
)

private data class ActivePairingDetails(
    val replyToken: String,
    val setupGeneration: Long,
    val status: PairingStatusDetails,
)

private fun PairingStatus.Active.activeDetails(): ActivePairingDetails = when (this) {
    is PairingStatus.CheckingTimeout -> ActivePairingDetails(replyToken, setupGeneration, PairingStatusDetails(message, showOnScreen, kind))
    is PairingStatus.Waiting -> ActivePairingDetails(replyToken, setupGeneration, PairingStatusDetails(message, showOnScreen, kind))
    is PairingStatus.Pairing -> ActivePairingDetails(replyToken, setupGeneration, PairingStatusDetails(message, showOnScreen, kind))
    else -> lateActiveDetails()
}

private fun PairingStatus.Active.lateActiveDetails(): ActivePairingDetails = when (this) {
    is PairingStatus.Connecting -> ActivePairingDetails(replyToken, setupGeneration, PairingStatusDetails(message, showOnScreen, kind))
    is PairingStatus.DisablingTimeout -> ActivePairingDetails(replyToken, setupGeneration, PairingStatusDetails(message, showOnScreen, kind))
    else -> ActivePairingDetails("", 0L, PairingStatusDetails("", false, AdbSetupStatusKind.Info))
}

private fun PairingStatus.details(): PairingStatusDetails = when (this) {
    is PairingStatus.Ready -> PairingStatusDetails(message, showOnScreen, kind)
    is PairingStatus.Finished -> PairingStatusDetails(message, showOnScreen, kind)
    is PairingStatus.Active -> activeDetails().status
}

val PairingStatus.message: String
    get() = details().message

val PairingStatus.showOnScreen: Boolean
    get() = details().showOnScreen

val PairingStatus.kind: AdbSetupStatusKind
    get() = details().kind

val PairingStatus.Active.replyToken: String
    get() = activeDetails().replyToken

val PairingStatus.Active.setupGeneration: Long
    get() = activeDetails().setupGeneration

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
                updateStatus { status -> applyInactivityTimeout(status, token, waiting) }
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
        val token = activeCheckingTokenOrPrepare()
        try {
            timeout.refresh()
        } catch (cancelled: CancellationException) {
            finishIfActive(token, "Pairing cancelled.")
            throw cancelled
        }
        val disabled = timeout.state.value.disabled
        updateStatus { status -> transitionToWaitingIfChecking(status, token, disabled) }
        return isNotFinished(state.value)
    }

    private fun activeCheckingTokenOrPrepare(): String {
        val current = state.value
        return if (current is PairingStatus.CheckingTimeout) current.replyToken else prepareAttempt()
    }

    private fun transitionToWaitingIfChecking(
        status: PairingStatus,
        token: String,
        timeoutDisabled: Boolean,
    ): PairingStatus {
        if (status !is PairingStatus.CheckingTimeout) return status
        return checkingToWaiting(status, token, timeoutDisabled)
    }

    private fun checkingToWaiting(
        status: PairingStatus.CheckingTimeout,
        token: String,
        timeoutDisabled: Boolean,
    ): PairingStatus =
        if (status.replyToken == token) {
            PairingStatus.Waiting(token, waitingMessage(timeoutDisabled), false, AdbSetupStatusKind.Info, status.setupGeneration)
        } else {
            status
        }

    private fun isNotFinished(status: PairingStatus): Boolean =
        status !is PairingStatus.Finished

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
        val validCode = validatedPairingCode(code)
        if (validCode == null) {
            transition(replyToken, PairingStatus.Waiting(nextToken, "Enter the six-digit pairing code.", true, AdbSetupStatusKind.Error))
            return
        }
        if (!transition(replyToken, PairingStatus.Pairing(nextToken, "Pairing with this phone...", true, AdbSetupStatusKind.Progress))) return
        try {
            runPairAndConnect(nextToken, validCode)
        } catch (cancelled: CancellationException) {
            finishIfActive(nextToken, "Pairing cancelled.")
            throw cancelled
        }
    }

    private fun validatedPairingCode(code: String?): String? =
        if (code != null && code.matches(Regex("[0-9]{6}"))) code else null

    private suspend fun runPairAndConnect(token: String, code: String) {
        val paired = runTimedStep(30_000) {
            val endpoint = setup.discoverEndpoint("_adb-tls-pairing._tcp.").getOrElse { return@runTimedStep Result.Failure(it) }
            setup.pair(endpoint.port, code)
        }
        if (paired !is Result.Success) {
            val message = if (paired == null) "Pairing timed out. Keep the pairing code dialog open and enter its current code again."
            else "Pairing failed. The code may be wrong or expired. Open a new pairing code and try again."
            transition(token, PairingStatus.Waiting(token, message, true, AdbSetupStatusKind.Error))
            return
        }
        if (!transition(token, PairingStatus.Connecting(token, "Paired. Connecting automatically...", true, AdbSetupStatusKind.Progress))) return
        completeConnection(token)
    }

    private suspend fun completeConnection(token: String) {
        val connected = runTimedStep(45_000) {
            val endpoint = setup.discoverEndpoint("_adb-tls-connect._tcp.").getOrElse { return@runTimedStep Result.Failure(it) }
            withContext(dispatchers.io) { setup.connect(endpoint.port) }
        }
        if (connected is Result.Success) {
            timeout.refresh()
            transition(token, PairingStatus.DisablingTimeout(token, DISABLE_TIMEOUT_MESSAGE, true, AdbSetupStatusKind.Info))
            return
        }
        val message = if (connected == null) "Paired, but connection timed out. Check Wireless debugging is on, then start pairing again."
        else "Paired, but connection failed. Check Wireless debugging is on, then start pairing again."
        transition(token, PairingStatus.Waiting(token, message, true, AdbSetupStatusKind.Error))
    }

    private suspend fun <T> runTimedStep(timeoutMs: Long, block: suspend () -> Result<T, String>): Result<T, String>? {
        val outcome = try {
            withTimeoutOrNull(timeoutMs.milliseconds) { block() }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
        currentCoroutineContext().ensureActive()
        return outcome
    }

    private fun applyInactivityTimeout(status: PairingStatus, token: String, waiting: Boolean): PairingStatus {
        if (!matchesTimeoutTarget(status, token, waiting)) return status
        val message = if (waiting) "Pairing timed out. Start setup again."
        else "Authorization timeout is still enabled. Open Developer options to disable it."
        return PairingStatus.Finished(message = message, showOnScreen = true, kind = AdbSetupStatusKind.Error)
    }

    private fun matchesTimeoutTarget(status: PairingStatus, token: String, waiting: Boolean): Boolean =
        status is PairingStatus.Active && status.replyToken == token && isTimeoutState(status, waiting)

    private fun isTimeoutState(status: PairingStatus.Active, waiting: Boolean): Boolean =
        status is PairingStatus.Waiting || (!waiting && status is PairingStatus.DisablingTimeout)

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

    private fun withGeneration(status: PairingStatus, generation: Long): PairingStatus =
        if (status is PairingStatus.Active) activeWithGeneration(status, generation) else status

    private fun activeWithGeneration(status: PairingStatus.Active, generation: Long): PairingStatus = when (status) {
        is PairingStatus.CheckingTimeout -> status.copy(setupGeneration = generation)
        is PairingStatus.Waiting -> status.copy(setupGeneration = generation)
        is PairingStatus.Pairing -> status.copy(setupGeneration = generation)
        else -> lateActiveWithGeneration(status, generation)
    }

    private fun lateActiveWithGeneration(status: PairingStatus.Active, generation: Long): PairingStatus = when (status) {
        is PairingStatus.Connecting -> status.copy(setupGeneration = generation)
        is PairingStatus.DisablingTimeout -> status.copy(setupGeneration = generation)
        else -> status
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
        if (isStaleGeneration(status, setup)) {
            return PairingStatus.Finished(status.message, status.showOnScreen, status.kind)
        }
        val connected = connection is AdbConnectionState.Connected
        return when (status) {
            is PairingStatus.Waiting -> projectWaiting(status, connected, timeout.disabled)
            is PairingStatus.DisablingTimeout -> projectDisablingTimeout(status, connected, timeout.disabled)
            else -> status
        }
    }

    private fun isStaleGeneration(status: PairingStatus, setup: AdbSetupState): Boolean =
        status is PairingStatus.Active && setup.setupGeneration > status.setupGeneration

    private fun projectWaiting(
        status: PairingStatus.Waiting,
        connected: Boolean,
        timeoutDisabled: Boolean,
    ): PairingStatus = when {
        connected && timeoutDisabled -> PairingStatus.Finished(READY_MESSAGE, true, AdbSetupStatusKind.Success)
        connected -> PairingStatus.DisablingTimeout(status.replyToken, DISABLE_TIMEOUT_MESSAGE, true, AdbSetupStatusKind.Info, status.setupGeneration)
        !status.showOnScreen -> status.copy(message = waitingMessage(timeoutDisabled))
        else -> status
    }

    private fun projectDisablingTimeout(
        status: PairingStatus.DisablingTimeout,
        connected: Boolean,
        timeoutDisabled: Boolean,
    ): PairingStatus = when {
        connected && timeoutDisabled -> PairingStatus.Finished(READY_MESSAGE, true, AdbSetupStatusKind.Success)
        !connected -> PairingStatus.Waiting(status.replyToken, waitingMessage(timeoutDisabled), false, AdbSetupStatusKind.Info, status.setupGeneration)
        else -> status
    }

    companion object {
        private const val DISABLE_TIMEOUT_MESSAGE = "Connected. Open Developer options and turn on Disable adb authorization timeout."
        private const val READY_MESSAGE = "Connected. Device control is ready."
    }
}
