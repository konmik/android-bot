package com.zoffl.android.bot.stateful.device

import android.util.Log
import com.zoffl.android.bot.gateway.device.AdbAuthorization
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.AdbTransportEvent
import com.zoffl.android.bot.gateway.device.AdbTransportStatus
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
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
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val stateful: Stateful<AdbConnectionState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = toState(transport.status()),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AdbConnectionState> = stateful.state

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.events.collect { event ->
                if (event is AdbTransportEvent.StatusChanged) applyStatus(event.status)
            }
        }
        applyStatus(transport.status())
    }

    suspend fun connect(port: Int, allowAuthorizationPrompt: Boolean = false): Result<Unit, String> = try {
        transport.connect(port, allowAuthorizationPrompt)
    } finally {
        applyStatus(transport.status())
    }

    suspend fun restartHelper(): Result<Unit, String> = try {
        transport.restartHelper()
    } finally {
        applyStatus(transport.status())
    }

    suspend fun disconnectTransport(expectedGeneration: Long? = null) {
        transport.disconnect(expectedGeneration)
        applyStatus(transport.status())
    }

    private fun applyStatus(status: AdbTransportStatus) {
        val next = toState(status)
        stateful.update { if (next.generation >= generation) next else this }
    }

    private fun toState(status: AdbTransportStatus): AdbConnectionState = when (status) {
        is AdbTransportStatus.Disconnected -> AdbConnectionState.Disconnected(status.generation, status.authorization)
        is AdbTransportStatus.Connecting -> AdbConnectionState.Connecting(status.generation, status.authorization)
        is AdbTransportStatus.Connected -> AdbConnectionState.Connected(status.generation, status.authorization)
    }
}
