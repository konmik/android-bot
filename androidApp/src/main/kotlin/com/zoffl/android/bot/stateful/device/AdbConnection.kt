package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.AdbAuthorization
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.AdbTransportStatus
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.handleFailure
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface AdbConnectionState {
    data class Disconnected(
        val generation: Long = 0,
        val authorization: AdbAuthorization = AdbAuthorization.Unknown,
    ) : AdbConnectionState
    data class Connecting(
        val generation: Long = 0,
        val authorization: AdbAuthorization = AdbAuthorization.Unknown,
    ) : AdbConnectionState
    data class Connected(
        val generation: Long = 0,
        val authorization: AdbAuthorization = AdbAuthorization.Accepted,
    ) : AdbConnectionState
}

val AdbConnectionState.generation: Long
    get() = when (this) {
        is AdbConnectionState.Disconnected -> generation
        is AdbConnectionState.Connecting -> generation
        is AdbConnectionState.Connected -> generation
    }

val AdbConnectionState.authorization: AdbAuthorization
    get() = when (this) {
        is AdbConnectionState.Disconnected -> authorization
        is AdbConnectionState.Connecting -> authorization
        is AdbConnectionState.Connected -> authorization
    }

class AdbConnection(
    private val transport: AdbTransport,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val epoch = AtomicLong(0L)
    private val stateLock = Any()
    private val mutableState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
    val state: StateFlow<AdbConnectionState> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.statusEvents.collect(::applyStatus)
        }
    }

    suspend fun connect(port: Int, allowAuthorizationPrompt: Boolean = false): Result<Unit, String> {
        val result = transport.connect(port, allowAuthorizationPrompt)
        reconcileConnectOutcome(result)
        return result
    }

    suspend fun reconnectHelper(): Result<Unit, String> {
        val result = transport.reconnectHelper()
        reconcileConnectOutcome(result)
        return result
    }

    suspend fun disconnectTransport(expectedGeneration: Long? = null) {
        val snapshot = mutableState.value
        if (!matchesExpectedGeneration(snapshot.generation, expectedGeneration)) return
        val fullDisconnect = expectedGeneration == null
        transport.disconnect(shutdownHelper = fullDisconnect).handleFailure { }
        commitDisconnectedState(snapshot.generation, nextDisconnectAuthorization(fullDisconnect, snapshot.authorization))
    }

    private fun matchesExpectedGeneration(currentGeneration: Long, expectedGeneration: Long?): Boolean =
        expectedGeneration == null || currentGeneration == expectedGeneration

    private fun nextDisconnectAuthorization(fullDisconnect: Boolean, current: AdbAuthorization): AdbAuthorization =
        if (fullDisconnect) AdbAuthorization.Unknown else current

    private fun commitDisconnectedState(expectedGeneration: Long, authorization: AdbAuthorization) {
        synchronized(stateLock) {
            mutableState.update { current ->
                if (current.generation != expectedGeneration) current
                else AdbConnectionState.Disconnected(epoch.incrementAndGet(), authorization)
            }
        }
    }

    private fun reconcileConnectOutcome(result: Result<Unit, String>) {
        when (result) {
            is Result.Success -> applyStatus(AdbTransportStatus.Connected(AdbAuthorization.Accepted))
            is Result.Failure -> clearConnectingAfterFailure()
        }
    }

    private fun clearConnectingAfterFailure() {
        synchronized(stateLock) {
            mutableState.update { current ->
                if (current is AdbConnectionState.Connecting) {
                    AdbConnectionState.Disconnected(current.generation, current.authorization)
                } else {
                    current
                }
            }
        }
    }

    private fun applyStatus(status: AdbTransportStatus) {
        synchronized(stateLock) {
            mutableState.update { current -> nextState(current, status) }
        }
    }

    private fun nextState(current: AdbConnectionState, status: AdbTransportStatus): AdbConnectionState {
        val generation = if (sameConnectionPhase(current, status)) current.generation else epoch.incrementAndGet()
        return when (status) {
            is AdbTransportStatus.Disconnected -> AdbConnectionState.Disconnected(generation, status.authorization)
            is AdbTransportStatus.Connecting -> AdbConnectionState.Connecting(generation, status.authorization)
            is AdbTransportStatus.Connected -> AdbConnectionState.Connected(generation, status.authorization)
        }
    }

    private fun sameConnectionPhase(current: AdbConnectionState, status: AdbTransportStatus): Boolean = when (status) {
        is AdbTransportStatus.Disconnected -> current is AdbConnectionState.Disconnected
        is AdbTransportStatus.Connecting -> current is AdbConnectionState.Connecting
        is AdbTransportStatus.Connected -> current is AdbConnectionState.Connected
    }
}
