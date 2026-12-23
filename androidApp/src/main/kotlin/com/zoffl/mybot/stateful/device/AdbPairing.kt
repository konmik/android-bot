package com.zoffl.mybot.stateful.device

import android.util.Log
import androidx.annotation.StringRes
import com.zoffl.mybot.R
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
        @StringRes val messageRes: Int? = null,
        val showOnScreen: Boolean = true,
        val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info,
    ) : PairingStatus

    sealed interface Active : PairingStatus

    data class CheckingTimeout(
        val replyToken: String,
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
        val setupGeneration: Long = 0L,
    ) : Active

    data class Waiting(
        val replyToken: String,
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
        val setupGeneration: Long = 0L,
    ) : Active

    data class Pairing(
        val replyToken: String,
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
        val setupGeneration: Long = 0L,
    ) : Active

    data class Connecting(
        val replyToken: String,
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
        val setupGeneration: Long = 0L,
    ) : Active

    data class DisablingTimeout(
        val replyToken: String,
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
        val setupGeneration: Long = 0L,
    ) : Active

    data class Finished(
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
    ) : PairingStatus
}

private data class PairingStatusDetails(
    @StringRes val messageRes: Int?,
    val showOnScreen: Boolean,
    val kind: AdbSetupStatusKind,
)

private data class ActivePairingDetails(
    val replyToken: String,
    val setupGeneration: Long,
    val status: PairingStatusDetails,
)

private fun PairingStatus.Active.activeDetails(): ActivePairingDetails = when (this) {
    is PairingStatus.CheckingTimeout -> ActivePairingDetails(replyToken, setupGeneration, PairingStatusDetails(messageRes, showOnScreen, kind))
    is PairingStatus.Waiting -> ActivePairingDetails(replyToken, setupGeneration, PairingStatusDetails(messageRes, showOnScreen, kind))
    is PairingStatus.Pairing -> ActivePairingDetails(replyToken, setupGeneration, PairingStatusDetails(messageRes, showOnScreen, kind))
    else -> lateActiveDetails()
}

private fun PairingStatus.Active.lateActiveDetails(): ActivePairingDetails = when (this) {
    is PairingStatus.Connecting -> ActivePairingDetails(replyToken, setupGeneration, PairingStatusDetails(messageRes, showOnScreen, kind))
    is PairingStatus.DisablingTimeout -> ActivePairingDetails(replyToken, setupGeneration, PairingStatusDetails(messageRes, showOnScreen, kind))
    else -> ActivePairingDetails("", 0L, PairingStatusDetails(null, false, AdbSetupStatusKind.Info))
}

private fun PairingStatus.details(): PairingStatusDetails = when (this) {
    is PairingStatus.Ready -> PairingStatusDetails(messageRes, showOnScreen, kind)
    is PairingStatus.Finished -> PairingStatusDetails(messageRes, showOnScreen, kind)
    is PairingStatus.Active -> activeDetails().status
}

@get:StringRes
val PairingStatus.messageRes: Int?
    get() = details().messageRes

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
            PairingStatus.CheckingTimeout(token, R.string.adb_pairing_status_checking, false, AdbSetupStatusKind.Progress, generation)
        }
        return token
    }

    suspend fun start(preparedToken: String? = null): Boolean {
        val token = resolveStartToken(preparedToken) ?: return false
        try {
            timeout.refresh()
        } catch (cancelled: CancellationException) {
            finishIfActive(token, R.string.adb_pairing_status_cancelled)
            throw cancelled
        }
        val disabled = timeout.state.value.disabled
        updateStatus { status -> transitionToWaitingIfChecking(status, token, disabled) }
        val current = state.value
        return current is PairingStatus.Active && current.replyToken == token
    }

    private fun resolveStartToken(preparedToken: String?): String? {
        val current = state.value
        if (preparedToken != null) {
            return if (current is PairingStatus.CheckingTimeout && current.replyToken == preparedToken) {
                preparedToken
            } else {
                null
            }
        }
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
            PairingStatus.Waiting(token, waitingMessageRes(timeoutDisabled), false, AdbSetupStatusKind.Info, status.setupGeneration)
        } else {
            status
        }

    fun cancel(replyToken: String?) {
        if (replyToken == null) return
        updateStatus { status ->
            if (status is PairingStatus.Active && status.replyToken == replyToken) {
                PairingStatus.Finished(R.string.adb_pairing_status_cancelled, true, AdbSetupStatusKind.Info)
            } else status
        }
    }

    suspend fun pairAndConnect(replyToken: String?, code: String?) {
        if (replyToken == null) return
        val nextToken = Uuid.random().toString()
        val validCode = validatedPairingCode(code)
        if (validCode == null) {
            transition(replyToken, PairingStatus.Waiting(nextToken, R.string.adb_pairing_status_enter_code, true, AdbSetupStatusKind.Error))
            return
        }
        if (!transition(replyToken, PairingStatus.Pairing(nextToken, R.string.adb_pairing_status_pairing, true, AdbSetupStatusKind.Progress))) return
        try {
            runPairAndConnect(nextToken, validCode)
        } catch (cancelled: CancellationException) {
            finishIfActive(nextToken, R.string.adb_pairing_status_cancelled)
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
            val messageRes = if (paired == null) R.string.adb_pairing_status_timeout else R.string.adb_pairing_status_failed
            transition(token, PairingStatus.Waiting(token, messageRes, true, AdbSetupStatusKind.Error))
            return
        }
        if (!transition(token, PairingStatus.Connecting(token, R.string.adb_pairing_status_connecting, true, AdbSetupStatusKind.Progress))) return
        completeConnection(token)
    }

    private suspend fun completeConnection(token: String) {
        val connected = runTimedStep(45_000) {
            val endpoint = setup.discoverEndpoint("_adb-tls-connect._tcp.").getOrElse { return@runTimedStep Result.Failure(it) }
            withContext(dispatchers.io) { setup.connect(endpoint.port) }
        }
        if (connected is Result.Success) {
            timeout.refresh()
            transition(token, PairingStatus.DisablingTimeout(token, R.string.adb_pairing_status_connected_timeout_required, true, AdbSetupStatusKind.Info))
            return
        }
        val messageRes = if (connected == null) R.string.adb_pairing_status_connection_timeout else R.string.adb_pairing_status_connection_failed
        transition(token, PairingStatus.Waiting(token, messageRes, true, AdbSetupStatusKind.Error))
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
        val messageRes = if (waiting) R.string.adb_pairing_status_setup_timeout else R.string.adb_pairing_status_timeout_still_enabled
        return PairingStatus.Finished(messageRes = messageRes, showOnScreen = true, kind = AdbSetupStatusKind.Error)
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

    private fun finishIfActive(token: String, @StringRes messageRes: Int) {
        updateStatus { status ->
            if (status is PairingStatus.Active && status.replyToken == token) {
                PairingStatus.Finished(messageRes, true, AdbSetupStatusKind.Info)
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

    @StringRes
    private fun waitingMessageRes(timeoutDisabled: Boolean): Int =
        if (timeoutDisabled) R.string.adb_pairing_status_open_wireless_debugging
        else R.string.adb_pairing_status_disable_timeout_and_pair

    private fun project(
        status: PairingStatus,
        setup: AdbSetupState,
        connection: AdbConnectionState,
        timeout: AdbAuthorizationTimeoutState,
    ): PairingStatus {
        if (isStaleGeneration(status, setup)) {
            return PairingStatus.Finished(status.messageRes, status.showOnScreen, status.kind)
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
        connected && timeoutDisabled -> PairingStatus.Finished(R.string.adb_pairing_status_connected_ready, true, AdbSetupStatusKind.Success)
        connected -> PairingStatus.DisablingTimeout(status.replyToken, R.string.adb_pairing_status_connected_timeout_required, true, AdbSetupStatusKind.Info, status.setupGeneration)
        !status.showOnScreen -> status.copy(messageRes = waitingMessageRes(timeoutDisabled))
        else -> status
    }

    private fun projectDisablingTimeout(
        status: PairingStatus.DisablingTimeout,
        connected: Boolean,
        timeoutDisabled: Boolean,
    ): PairingStatus = when {
        connected && timeoutDisabled -> PairingStatus.Finished(R.string.adb_pairing_status_connected_ready, true, AdbSetupStatusKind.Success)
        !connected -> PairingStatus.Waiting(status.replyToken, waitingMessageRes(timeoutDisabled), false, AdbSetupStatusKind.Info, status.setupGeneration)
        else -> status
    }
}
