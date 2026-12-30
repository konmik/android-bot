package com.zoffl.android.bot.stateful.device

import androidx.annotation.StringRes
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbPairingClient
import com.zoffl.android.bot.gateway.device.awaitAdbEndpoint
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.getAndUpdate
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

val PairingStatus.Active.setupGeneration: Long
    get() = when (this) {
        is PairingStatus.CheckingTimeout -> setupGeneration
        is PairingStatus.Waiting -> setupGeneration
        is PairingStatus.Pairing -> setupGeneration
        is PairingStatus.Connecting -> setupGeneration
        is PairingStatus.DisablingTimeout -> setupGeneration
    }

private data class InactivityTarget(
    val token: String,
    val waiting: Boolean,
)

class AdbPairing(
    private val connection: AdbConnection,
    private val setup: AndroidAdbSetup,
    private val timeout: AdbAuthorizationTimeout,
    private val discovery: AdbDiscovery,
    private val pairingClient: AdbPairingClient,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val timerLock = Any()
    private var inactivityTarget: InactivityTarget? = null
    private var inactivityJob: Job? = null
    private val mutableState = MutableStateFlow(
        reconcilePairingStatus(
            PairingStatus.Ready(),
            setup.state.value,
            connection.state.value,
            timeout.state.value,
        ),
    )
    val state: StateFlow<PairingStatus> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(setup.state, connection.state, timeout.state, ::Triple).collect { [setupState, connState, timeoutState] ->
                updateState { current ->
                    reconcilePairingStatus(current, setupState, connState, timeoutState)
                }
            }
        }
    }

    fun prepareAttempt(): String {
        val token = Uuid.random().toString()
        val generation = setup.state.value.setupGeneration
        updateState {
            PairingStatus.CheckingTimeout(
                replyToken = token,
                messageRes = R.string.adb_pairing_status_checking,
                showOnScreen = false,
                kind = AdbSetupStatusKind.Progress,
                setupGeneration = generation,
            )
        }
        return token
    }

    suspend fun start(preparedToken: String = prepareAttempt()): Boolean {
        timeout.startObserving()
        if (!matchesStage(mutableState.value, PairingStatus.CheckingTimeout::class, preparedToken)) return false
        val refreshed = refreshTimeoutForStart(preparedToken)
        val timeoutDisabled = refreshed.getOrElse { timeout.state.value.disabled }
        val updated = advanceFromChecking(preparedToken, timeoutDisabled)
        return isActiveToken(updated, preparedToken)
    }

    fun cancel(replyToken: String) = finishIfActive(replyToken, R.string.adb_pairing_status_cancelled)

    suspend fun pairAndConnect(replyToken: String, code: String?) {
        timeout.startObserving()
        val nextToken = Uuid.random().toString()
        val validCode = code?.takeIf { it.matches(Regex("[0-9]{6}")) }
        if (validCode == null) {
            transitionFrom(PairingStatus.Waiting::class, replyToken) { generation ->
                PairingStatus.Waiting(nextToken, R.string.adb_pairing_status_enter_code, true, AdbSetupStatusKind.Error, generation)
            }
            return
        }
        val entered = transitionFrom(PairingStatus.Waiting::class, replyToken) { generation ->
            PairingStatus.Pairing(nextToken, R.string.adb_pairing_status_pairing, true, AdbSetupStatusKind.Progress, generation)
        }
        if (!entered) return
        try {
            runPairAndConnect(nextToken, validCode)
        } catch (cancelled: CancellationException) {
            finishIfActive(nextToken, R.string.adb_pairing_status_cancelled)
            throw cancelled
        }
    }

    private fun updateState(transform: (PairingStatus) -> PairingStatus): PairingStatus {
        val updated = mutableState.updateAndGet(transform)
        syncInactivityTimer()
        return updated
    }

    private fun syncInactivityTimer() {
        var toCancel: Job? = null
        var toStart: Job? = null
        synchronized(timerLock) {
            val next = inactivityTargetOf(mutableState.value)
            if (next == inactivityTarget) return
            toCancel = inactivityJob
            inactivityTarget = next
            toStart = if (next != null) createInactivityJob(next) else null
            inactivityJob = toStart
        }
        toCancel?.cancel()
        toStart?.start()
    }

    private fun createInactivityJob(target: InactivityTarget): Job =
        scope.launch(start = CoroutineStart.LAZY) {
            delay(5.minutes)
            updateState { current -> applyInactivityTimeout(current, target) }
        }

    private fun inactivityTargetOf(status: PairingStatus): InactivityTarget? = when (status) {
        is PairingStatus.Waiting -> InactivityTarget(status.replyToken, true)
        is PairingStatus.DisablingTimeout -> InactivityTarget(status.replyToken, false)
        else -> null
    }

    private fun matchesStage(
        status: PairingStatus,
        expectedStage: KClass<out PairingStatus.Active>,
        token: String,
    ): Boolean = status is PairingStatus.Active && expectedStage.isInstance(status) && status.replyToken == token

    private fun isActiveToken(status: PairingStatus, token: String): Boolean =
        status is PairingStatus.Active && status.replyToken == token

    private suspend fun refreshTimeoutForStart(preparedToken: String): Result<Boolean, String> = try {
        timeout.refresh()
    } catch (cancelled: CancellationException) {
        finishIfActive(preparedToken, R.string.adb_pairing_status_cancelled)
        throw cancelled
    }

    private fun advanceFromChecking(preparedToken: String, timeoutDisabled: Boolean): PairingStatus {
        val setupState = setup.state.value
        val connState = connection.state.value
        val timeoutState = AdbAuthorizationTimeoutState(disabled = timeoutDisabled)
        return updateState { current ->
            if (!matchesStage(current, PairingStatus.CheckingTimeout::class, preparedToken)) {
                current
            } else {
                val waiting = PairingStatus.Waiting(
                    replyToken = preparedToken,
                    messageRes = waitingMessageRes(timeoutDisabled),
                    showOnScreen = false,
                    kind = AdbSetupStatusKind.Info,
                    setupGeneration = (current as PairingStatus.CheckingTimeout).setupGeneration,
                )
                reconcilePairingStatus(waiting, setupState, connState, timeoutState)
            }
        }
    }

    private suspend fun runPairAndConnect(token: String, code: String) {
        val paired = runTimedStep(30_000) {
            val endpoint = discovery.endpoints("_adb-tls-pairing._tcp.").awaitAdbEndpoint()
                .getOrElse { return@runTimedStep Result.Failure(it) }
            pairingClient.pair(endpoint.port, code)
        }
        if (paired !is Result.Success) {
            val messageRes = if (paired == null) R.string.adb_pairing_status_timeout else R.string.adb_pairing_status_failed
            transitionFrom(PairingStatus.Pairing::class, token) { generation ->
                PairingStatus.Waiting(token, messageRes, true, AdbSetupStatusKind.Error, generation)
            }
            return
        }
        val connecting = transitionFrom(PairingStatus.Pairing::class, token) { generation ->
            PairingStatus.Connecting(token, R.string.adb_pairing_status_connecting, true, AdbSetupStatusKind.Progress, generation)
        }
        if (!connecting) return
        completeConnection(token)
    }

    private suspend fun completeConnection(token: String) {
        val connected = runTimedStep(45_000) {
            val endpoint = discovery.endpoints("_adb-tls-connect._tcp.").awaitAdbEndpoint()
                .getOrElse { return@runTimedStep Result.Failure(it) }
            withContext(dispatchers.io) { setup.connect(endpoint.port) }
        }
        if (connected is Result.Success) {
            finishConnectedAttempt(token)
            return
        }
        val messageRes = if (connected == null) R.string.adb_pairing_status_connection_timeout else R.string.adb_pairing_status_connection_failed
        transitionFrom(PairingStatus.Connecting::class, token) { generation ->
            PairingStatus.Waiting(token, messageRes, true, AdbSetupStatusKind.Error, generation)
        }
    }

    private suspend fun finishConnectedAttempt(token: String) {
        val refreshed = timeout.refresh()
        val timeoutDisabled = refreshed.getOrElse { timeout.state.value.disabled }
        val setupState = setup.state.value
        val connState = connection.state.value
        val timeoutState = AdbAuthorizationTimeoutState(disabled = timeoutDisabled)
        updateState { current ->
            if (!matchesStage(current, PairingStatus.Connecting::class, token)) {
                current
            } else {
                val disabling = PairingStatus.DisablingTimeout(
                    replyToken = token,
                    messageRes = R.string.adb_pairing_status_connected_timeout_required,
                    showOnScreen = true,
                    kind = AdbSetupStatusKind.Info,
                    setupGeneration = (current as PairingStatus.Connecting).setupGeneration,
                )
                reconcilePairingStatus(disabling, setupState, connState, timeoutState)
            }
        }
    }

    private suspend fun <T> runTimedStep(timeoutMs: Long, block: suspend () -> Result<T, String>): Result<T, String>? {
        val outcome = withTimeoutOrNull(timeoutMs.milliseconds) { block() }
        currentCoroutineContext().ensureActive()
        return outcome
    }

    private fun applyInactivityTimeout(status: PairingStatus, target: InactivityTarget): PairingStatus {
        val expectedStage = if (target.waiting) PairingStatus.Waiting::class else PairingStatus.DisablingTimeout::class
        if (!matchesStage(status, expectedStage, target.token)) return status
        val messageRes = if (target.waiting) R.string.adb_pairing_status_setup_timeout else R.string.adb_pairing_status_timeout_still_enabled
        return PairingStatus.Finished(messageRes = messageRes, showOnScreen = true, kind = AdbSetupStatusKind.Error)
    }

    private fun finishIfActive(token: String, @StringRes messageRes: Int) {
        updateState { current ->
            if (isActiveToken(current, token)) {
                PairingStatus.Finished(messageRes, true, AdbSetupStatusKind.Info)
            } else {
                current
            }
        }
    }

    private fun transitionFrom(
        expectedStage: KClass<out PairingStatus.Active>,
        expectedToken: String,
        nextFor: (Long) -> PairingStatus.Active,
    ): Boolean {
        val before = mutableState.getAndUpdate { current ->
            if (matchesStage(current, expectedStage, expectedToken)) {
                nextFor((current as PairingStatus.Active).setupGeneration)
            } else {
                current
            }
        }
        if (!matchesStage(before, expectedStage, expectedToken)) return false
        syncInactivityTimer()
        return true
    }
}

@StringRes
private fun waitingMessageRes(timeoutDisabled: Boolean): Int =
    if (timeoutDisabled) R.string.adb_pairing_status_open_wireless_debugging
    else R.string.adb_pairing_status_disable_timeout_and_pair

private fun reconcilePairingStatus(
    status: PairingStatus,
    setupState: AdbSetupState,
    connectionState: AdbConnectionState,
    timeoutState: AdbAuthorizationTimeoutState,
): PairingStatus {
    if (isStaleActiveAttempt(status, setupState.setupGeneration)) {
        return PairingStatus.Finished(status.messageRes, status.showOnScreen, status.kind)
    }
    val connected = connectionState is AdbConnectionState.Connected
    val timeoutDisabled = timeoutState.disabled
    return when (status) {
        is PairingStatus.Waiting -> reconcileWaiting(status, connected, timeoutDisabled)
        is PairingStatus.DisablingTimeout -> reconcileDisablingTimeout(status, connected, timeoutDisabled)
        else -> status
    }
}

private fun isStaleActiveAttempt(status: PairingStatus, observedSetupGeneration: Long): Boolean =
    status is PairingStatus.Active && observedSetupGeneration > status.setupGeneration

private fun reconcileWaiting(
    status: PairingStatus.Waiting,
    connected: Boolean,
    timeoutDisabled: Boolean,
): PairingStatus = when {
    connected and timeoutDisabled -> PairingStatus.Finished(R.string.adb_pairing_status_connected_ready, true, AdbSetupStatusKind.Success)
    connected -> PairingStatus.DisablingTimeout(
        replyToken = status.replyToken,
        messageRes = R.string.adb_pairing_status_connected_timeout_required,
        showOnScreen = true,
        kind = AdbSetupStatusKind.Info,
        setupGeneration = status.setupGeneration,
    )
    !status.showOnScreen -> status.copy(messageRes = waitingMessageRes(timeoutDisabled))
    else -> status
}

private fun reconcileDisablingTimeout(
    status: PairingStatus.DisablingTimeout,
    connected: Boolean,
    timeoutDisabled: Boolean,
): PairingStatus = when {
    connected and timeoutDisabled -> PairingStatus.Finished(R.string.adb_pairing_status_connected_ready, true, AdbSetupStatusKind.Success)
    !connected -> PairingStatus.Waiting(
        replyToken = status.replyToken,
        messageRes = waitingMessageRes(timeoutDisabled),
        showOnScreen = false,
        kind = AdbSetupStatusKind.Info,
        setupGeneration = status.setupGeneration,
    )
    else -> status
}
