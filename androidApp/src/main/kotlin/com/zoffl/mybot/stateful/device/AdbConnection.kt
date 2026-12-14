package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.AdbAuthorization
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.AdbTransportEvent
import com.zoffl.mybot.gateway.device.AdbTransportSnapshot
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AdbConnectionState(
    val connected: Boolean = false,
    val generation: Long = 0,
    val connecting: Boolean = false,
    val authorization: AdbAuthorization = AdbAuthorization.Unknown,
)

class AdbConnection(
    private val transport: AdbTransport,
    private val leases: AdbInputLeases,
    ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val mutableState = MutableStateFlow(connectionState(transport.snapshot()))
    val state: StateFlow<AdbConnectionState> = mutableState.asStateFlow()

    init {
        scope.launch {
            transport.events.collect { event ->
                if (event == AdbTransportEvent.Disconnected) leases.clear()
                sync()
            }
        }
    }

    suspend fun connect(port: Int, allowAuthorizationPrompt: Boolean = false): Result<Unit, String> = try {
        transport.connect(port, allowAuthorizationPrompt)
    } finally {
        sync()
    }

    suspend fun restartHelper(): Result<Unit, String> = try {
        transport.restartHelper()
    } finally {
        sync()
    }

    fun disconnectTransport(expectedGeneration: Long? = null) {
        if (transport.disconnect(expectedGeneration)) leases.clear()
        sync()
    }

    private fun sync() {
        mutableState.update { connectionState(transport.snapshot()) }
    }

    private fun connectionState(snapshot: AdbTransportSnapshot) = AdbConnectionState(
        connected = snapshot.connected,
        generation = snapshot.generation,
        connecting = snapshot.connecting,
        authorization = snapshot.authorization,
    )
}
