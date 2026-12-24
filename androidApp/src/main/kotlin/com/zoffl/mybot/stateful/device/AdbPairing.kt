package com.zoffl.mybot.stateful.device

import android.util.Log
import androidx.annotation.StringRes
import com.zoffl.mybot.R
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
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

private data class PairingStatusDetails(
    @StringRes val messageRes: Int?,
    val showOnScreen: Boolean,
    val kind: AdbSetupStatusKind,
)

private data class ActivePairingDetails(
    val replyToken: String,
    val status: PairingStatusDetails,
)

private data class PairingRecord(
    val status: PairingStatus,
    val setupGeneration: Long = 0L,
    val setup: AdbSetupState,
    val connection: AdbConnectionState,
    val timeout: AdbAuthorizationTimeoutState,
)

private fun PairingStatus.Active.activeDetails(): ActivePairingDetails = when (this) {
    is PairingStatus.CheckingTimeout -> ActivePairingDetails(replyToken, PairingStatusDetails(messageRes, showOnScreen, kind))
    is PairingStatus.Waiting -> ActivePairingDetails(replyToken, PairingStatusDetails(messageRes, showOnScreen, kind))
    is PairingStatus.Pairing -> ActivePairingDetails(replyToken, PairingStatusDetails(messageRes, showOnScreen, kind))
    is PairingStatus.Connecting -> ActivePairingDetails(replyToken, PairingStatusDetails(messageRes, showOnScreen, kind))
    is PairingStatus.DisablingTimeout -> ActivePairingDetails(replyToken, PairingStatusDetails(messageRes, showOnScreen, kind))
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

@OptIn(ExperimentalUuidApi::class)
class AdbPairing(
    private val connection: AdbConnection,
    private val setup: AndroidAdbSetup,
    private val timeout: AdbAuthorizationTimeout,
    private val dispatchers: AppDispatchers,
) {
    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("AdbPairing", "Unexpected ADB pairing failure.", error)
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate + exceptionHandler)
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
    val state: StateFlow<PairingStatus> = internals
        .map { it.status }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, internals.value.status)

    init {
        timeout.startObserving()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(setup.state, connection.state, timeout.state, ::Triple).collect { (setupState, connState, timeoutState) ->
                internals.update { current ->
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
                internals.update { current ->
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
        internals.update { current ->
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

    suspend fun start(preparedToken: String? = null): Boolean {
        val token = resolveStartToken(preparedToken) ?: return false
        try {
            timeout.refresh()
        } catch (cancelled: CancellationException) {
            finishIfActive(token, R.string.adb_pairing_status_cancelled)
            throw cancelled
        }
        val setupState = setup.state.value
        val connState = connection.state.value
        val timeoutState = timeout.state.value
        val updated = internals.updateAndGet { current ->
            val next = transitionToWaitingIfChecking(current.status, token, timeoutState.disabled)
            projectRecord(current.copy(status = next, setup = setupState, connection = connState, timeout = timeoutState))
        }
        return updated.status is PairingStatus.Active && updated.status.replyToken == token
    }

    private fun resolveStartToken(preparedToken: String?): String? {
        if (preparedToken != null) {
            val current = internals.value.status
            return if (current is PairingStatus.CheckingTimeout && current.replyToken == preparedToken) preparedToken else null
        }
        val newToken = Uuid.random().toString()
        val setupState = setup.state.value
        val connState = connection.state.value
        val timeoutState = timeout.state.value
        val updated = internals.updateAndGet { current ->
            if (current.status is PairingStatus.CheckingTimeout) {
                current
            } else {
                projectRecord(
                    current.copy(
                        status = PairingStatus.CheckingTimeout(newToken, R.string.adb_pairing_status_checking, false, AdbSetupStatusKind.Progress),
                        setupGeneration = setupState.setupGeneration,
                        setup = setupState,
                        connection = connState,
                        timeout = timeoutState,
                    ),
                )
            }
        }
        return (updated.status as? PairingStatus.CheckingTimeout)?.replyToken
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

    fun cancel(replyToken: String?) {
        if (replyToken == null) return
        internals.update { current ->
            if (current.status is PairingStatus.Active && current.status.replyToken == replyToken) {
                projectRecord(current.copy(status = PairingStatus.Finished(R.string.adb_pairing_status_cancelled, true, AdbSetupStatusKind.Info)))
            } else {
                current
            }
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

    private fun finishIfActive(token: String, @StringRes messageRes: Int) {
        internals.update { current ->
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
        val updated = internals.updateAndGet { current ->
            if (current.status is PairingStatus.Active && current.status.replyToken == expectedToken) {
                projectRecord(current.copy(status = next, setup = setupState, connection = connState, timeout = timeoutState))
            } else {
                current
            }
        }
        val resultStatus = updated.status
        return resultStatus is PairingStatus.Active && next is PairingStatus.Active &&
            resultStatus::class == next::class && resultStatus.replyToken == next.replyToken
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
