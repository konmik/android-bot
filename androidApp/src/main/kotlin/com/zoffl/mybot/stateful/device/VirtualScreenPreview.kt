package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.AdbPreviewEvent
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface VirtualScreenPreviewState {
    data object Hidden : VirtualScreenPreviewState
    data object Disconnected : VirtualScreenPreviewState
    data object Inactive : VirtualScreenPreviewState
    data class Frame(
        val width: Int,
        val height: Int,
        val jpegBase64: String,
        val revision: Long,
        val connectionGeneration: Long,
    ) : VirtualScreenPreviewState
}

fun reconcileVirtualScreenPreview(
    current: VirtualScreenPreviewState,
    connection: AdbConnectionState,
): VirtualScreenPreviewState = when {
    current is VirtualScreenPreviewState.Hidden -> VirtualScreenPreviewState.Hidden
    connection !is AdbConnectionState.Connected -> VirtualScreenPreviewState.Disconnected
    current is VirtualScreenPreviewState.Frame && current.connectionGeneration == connection.generation -> current
    else -> VirtualScreenPreviewState.Inactive
}

class VirtualScreenPreview(
    private val transport: AdbTransport,
    private val connection: AdbConnection,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val stateful: Stateful<VirtualScreenPreviewState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = reconcileVirtualScreenPreview(VirtualScreenPreviewState.Hidden, connection.state.value),
        reduce = { conn -> reconcileVirtualScreenPreview(this, conn) },
        combined = connection.state,
    )
    val state: StateFlow<VirtualScreenPreviewState> = stateful.state
    private val syncSignals = Channel<Unit>(Channel.CONFLATED)
    private val nextRevision = AtomicLong(0L)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.previewEvents.collect { event ->
                val revision = if (event is AdbPreviewEvent.Frame) nextRevision.incrementAndGet() else 0L
                val currentConnection = connection.state.value
                if (currentConnection is AdbConnectionState.Connected && currentConnection.generation == event.connectionGeneration) {
                    stateful.update {
                        if (this is VirtualScreenPreviewState.Hidden) this
                        else when (event) {
                            is AdbPreviewEvent.Inactive -> VirtualScreenPreviewState.Inactive
                            is AdbPreviewEvent.Frame -> VirtualScreenPreviewState.Frame(
                                width = event.width,
                                height = event.height,
                                jpegBase64 = event.jpegBase64,
                                revision = revision,
                                connectionGeneration = event.connectionGeneration,
                            )
                        }
                    }
                }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.state.collect {
                syncSignals.trySend(Unit)
            }
        }
        scope.launch {
            var syncedGeneration: Long? = null
            var syncedEnabled = false
            for (signal in syncSignals) {
                while (true) {
                    val conn = connection.state.value
                    val desiredEnabled = state.value !is VirtualScreenPreviewState.Hidden
                    if (conn !is AdbConnectionState.Connected) {
                        syncedGeneration = null
                        syncedEnabled = false
                        break
                    }
                    if (syncedGeneration == conn.generation && syncedEnabled == desiredEnabled) {
                        break
                    }
                    if (!desiredEnabled && syncedGeneration != conn.generation) {
                        syncedGeneration = conn.generation
                        syncedEnabled = false
                        break
                    }
                    val result = transport.setPreviewEnabled(desiredEnabled)
                    if (result is Result.Success) {
                        syncedGeneration = conn.generation
                        syncedEnabled = desiredEnabled
                    } else {
                        break
                    }
                }
            }
        }
    }

    fun toggle() {
        val currentConnection = connection.state.value
        stateful.update {
            if (this is VirtualScreenPreviewState.Hidden) {
                if (currentConnection is AdbConnectionState.Connected) VirtualScreenPreviewState.Inactive
                else VirtualScreenPreviewState.Disconnected
            } else {
                VirtualScreenPreviewState.Hidden
            }
        }
        syncSignals.trySend(Unit)
    }

    fun hide() {
        stateful.update { VirtualScreenPreviewState.Hidden }
        syncSignals.trySend(Unit)
    }
}
