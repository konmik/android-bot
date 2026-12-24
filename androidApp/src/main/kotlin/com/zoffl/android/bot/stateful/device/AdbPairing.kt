package com.zoffl.android.bot.stateful.device

import androidx.annotation.StringRes
import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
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
    ) : Active

    data class Waiting(
        val replyToken: String,
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
    ) : Active

    data class Pairing(
        val replyToken: String,
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
    ) : Active

    data class Connecting(
        val replyToken: String,
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
    ) : Active

    data class DisablingTimeout(
        val replyToken: String,
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
    ) : Active

    data class Finished(
        @StringRes val messageRes: Int?,
        val showOnScreen: Boolean,
        val kind: AdbSetupStatusKind,
    ) : PairingStatus
}

private data class PairingStatusSummary(
    @StringRes val messageRes: Int?,
    val showOnScreen: Boolean,
    val kind: AdbSetupStatusKind,
)

private fun PairingStatus.Active.activeSummary(): PairingStatusSummary = when (this) {
    is PairingStatus.CheckingTimeout -> PairingStatusSummary(messageRes, showOnScreen, kind)
    is PairingStatus.Waiting -> PairingStatusSummary(messageRes, showOnScreen, kind)
    is PairingStatus.Pairing -> PairingStatusSummary(messageRes, showOnScreen, kind)
    is PairingStatus.Connecting -> PairingStatusSummary(messageRes, showOnScreen, kind)
    is PairingStatus.DisablingTimeout -> PairingStatusSummary(messageRes, showOnScreen, kind)
}

private fun PairingStatus.statusSummary(): PairingStatusSummary = when (this) {
    is PairingStatus.Active -> activeSummary()
    is PairingStatus.Ready -> PairingStatusSummary(messageRes, showOnScreen, kind)
    is PairingStatus.Finished -> PairingStatusSummary(messageRes, showOnScreen, kind)
}

@get:StringRes
val PairingStatus.messageRes: Int?
    get() = statusSummary().messageRes

val PairingStatus.showOnScreen: Boolean
    get() = statusSummary().showOnScreen

val PairingStatus.kind: AdbSetupStatusKind
    get() = statusSummary().kind

val PairingStatus.Active.replyToken: String
    get() = when (this) {
        is PairingStatus.CheckingTimeout -> replyToken
        is PairingStatus.Waiting -> replyToken
        is PairingStatus.Pairing -> replyToken
        is PairingStatus.Connecting -> replyToken
        is PairingStatus.DisablingTimeout -> replyToken
    }

private data class PairingRecord(
    val status: PairingStatus,
    val setupGeneration: Long = 0L,
    val setup: AdbSetupState,
    val connection: AdbConnectionState,
    val timeout: AdbAuthorizationTimeoutState,
)

@OptIn(ExperimentalUuidApi::class)
class AdbPairing(
    private val connection: AdbConnection,
    private val setup: AndroidAdbSetup,
    private val timeout: AdbAuthorizationTimeout,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val internals = MutableStateFlow(
        projectRecord(
            PairingRecord(
                status = PairingStatus.Ready(),
                setupGeneration = 0L,
                setup = setup.state.value,
                connection = connection.state.value,
                timeout = timeout.state.value,
            ),
        ),
    )
    private val completionEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    val completions: Flow<Unit> = completionEvents.asSharedFlow()
    val state: StateFlow<PairingStatus> = internals
        .map { it.status }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, internals.value.status)

    init {
        timeout.startObserving()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(setup.state, connection.state, timeout.state, ::Triple).collect { (setupState, connState, timeoutState) ->
                updateRecord { current ->
                    projectRecord(current.copy(setup = setupState, connection = connState, timeout = timeoutState))
                }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            internals.map { record ->
                when (val status = record.status) {
                    is PairingStatus.Waiting -> status.replyToken to true
                    is PairingStatus.DisablingTimeout -> status.replyToken to false
                    else -> null
                }
            }.distinctUntilChanged().collectLatest { entry ->
                if (entry == null) return@collectLatest
                val (token, waiting) = entry
                delay(5.minutes)
                updateRecord { current ->
                    projectRecord(current.copy(status = applyInactivityTimeout(current.status, token, waiting)))
                }
            }
        }
    }

    fun prepareAttempt(): String {
        val token = Uuid.random().toString()
        val setupState = setup.state.value
        val connState = connection.state.value
        val timeoutState = timeout.state.value
        updateRecord { current ->
            projectRecord(
                current.copy(
                    status = PairingStatus.CheckingTimeout(token, R.string.adb_pairing_status_checking, false, AdbSetupStatusKind.Progress),
                    setupGeneration = setupState.setupGeneration,
                    setup = setupState,
                    connection = connState,
                    timeout = timeoutState,
                ),
            )
        }
        return token
    }

    suspend fun start(preparedToken: String = prepareAttempt()): Boolean {
        if (!isCheckingToken(internals.value.status, preparedToken)) return false
        refreshTimeoutForStart(preparedToken)
        val updated = advanceFromChecking(preparedToken)
        return isActiveToken(updated.status, preparedToken)
    }

    private fun isCheckingToken(status: PairingStatus, token: String): Boolean =
        status is PairingStatus.CheckingTimeout && status.replyToken == token

    private fun isActiveToken(status: PairingStatus, token: String): Boolean =
        status is PairingStatus.Active && status.replyToken == token

    private suspend fun refreshTimeoutForStart(preparedToken: String) {
        try {
            timeout.refresh()
        } catch (cancelled: CancellationException) {
            finishIfActive(preparedToken, R.string.adb_pairing_status_cancelled)
            throw cancelled
        }
    }

    private fun advanceFromChecking(preparedToken: String): PairingRecord {
        val setupState = setup.state.value
        val connState = connection.state.value
        val timeoutState = timeout.state.value
        return updateRecord { state ->
            val next = transitionToWaitingIfChecking(state.status, preparedToken, timeoutState.disabled)
            projectRecord(state.copy(status = next, setup = setupState, connection = connState, timeout = timeoutState))
        }
    }

    private fun transitionToWaitingIfChecking(
        status: PairingStatus,
        token: String,
        timeoutDisabled: Boolean,
    ): PairingStatus =
        if (status is PairingStatus.CheckingTimeout && status.replyToken == token) {
            PairingStatus.Waiting(token, waitingMessageRes(timeoutDisabled), false, AdbSetupStatusKind.Info)
        } else {
            status
        }

    fun cancel(replyToken: String) {
        updateRecord { current ->
            if (current.status is PairingStatus.Active && current.status.replyToken == replyToken) {
                projectRecord(current.copy(status = PairingStatus.Finished(R.string.adb_pairing_status_cancelled, true, AdbSetupStatusKind.Info)))
            } else {
                current
            }
        }
    }

    suspend fun pairAndConnect(replyToken: String, code: String?) {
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

    private fun finishIfActive(token: String, @StringRes messageRes: Int) {
        updateRecord { current ->
            if (current.status is PairingStatus.Active && current.status.replyToken == token) {
                projectRecord(current.copy(status = PairingStatus.Finished(messageRes, true, AdbSetupStatusKind.Info)))
            } else {
                current
            }
        }
    }

    private fun transition(expectedToken: String, next: PairingStatus): Boolean {
        val setupState = setup.state.value
        val connState = connection.state.value
        val timeoutState = timeout.state.value
        val updated = updateRecord { current ->
            if (isActiveToken(current.status, expectedToken)) {
                projectRecord(current.copy(status = next, setup = setupState, connection = connState, timeout = timeoutState))
            } else {
                current
            }
        }
        return matchesActiveTransition(updated.status, next)
    }

    private fun updateRecord(transform: (PairingRecord) -> PairingRecord): PairingRecord {
        while (true) {
            val previous = internals.value
            val updated = transform(previous)
            if (internals.compareAndSet(previous, updated)) {
                if (isSuccessCompletionTransition(previous.status, updated.status)) {
                    completionEvents.tryEmit(Unit)
                }
                return updated
            }
        }
    }

    private fun isSuccessCompletionTransition(previous: PairingStatus, updated: PairingStatus): Boolean =
        previous !is PairingStatus.Finished && updated is PairingStatus.Finished && updated.kind == AdbSetupStatusKind.Success

    private fun matchesActiveTransition(resultStatus: PairingStatus, next: PairingStatus): Boolean {
        if (resultStatus !is PairingStatus.Active || next !is PairingStatus.Active) return false
        return resultStatus::class == next::class && resultStatus.replyToken == next.replyToken
    }

    @StringRes
    private fun waitingMessageRes(timeoutDisabled: Boolean): Int =
        if (timeoutDisabled) R.string.adb_pairing_status_open_wireless_debugging
        else R.string.adb_pairing_status_disable_timeout_and_pair

    private fun projectRecord(record: PairingRecord): PairingRecord {
        val status = record.status
        if (status is PairingStatus.Active && record.setup.setupGeneration > record.setupGeneration) {
            return record.copy(status = PairingStatus.Finished(status.messageRes, status.showOnScreen, status.kind))
        }
        val connected = record.connection is AdbConnectionState.Connected
        val timeoutDisabled = record.timeout.disabled
        val projected = when (status) {
            is PairingStatus.Waiting -> projectWaiting(status, connected, timeoutDisabled)
            is PairingStatus.DisablingTimeout -> projectDisablingTimeout(status, connected, timeoutDisabled)
            else -> status
        }
        return record.copy(status = projected)
    }

    private fun projectWaiting(
        status: PairingStatus.Waiting,
        connected: Boolean,
        timeoutDisabled: Boolean,
    ): PairingStatus = when {
        connected && timeoutDisabled -> PairingStatus.Finished(R.string.adb_pairing_status_connected_ready, true, AdbSetupStatusKind.Success)
        connected -> PairingStatus.DisablingTimeout(status.replyToken, R.string.adb_pairing_status_connected_timeout_required, true, AdbSetupStatusKind.Info)
        !status.showOnScreen -> status.copy(messageRes = waitingMessageRes(timeoutDisabled))
        else -> status
    }

    private fun projectDisablingTimeout(
        status: PairingStatus.DisablingTimeout,
        connected: Boolean,
        timeoutDisabled: Boolean,
    ): PairingStatus = when {
        connected && timeoutDisabled -> PairingStatus.Finished(R.string.adb_pairing_status_connected_ready, true, AdbSetupStatusKind.Success)
        !connected -> PairingStatus.Waiting(status.replyToken, waitingMessageRes(timeoutDisabled), false, AdbSetupStatusKind.Info)
        else -> status
    }
}
