package com.zoffl.mybot.stateful.device

import android.view.Surface
import com.zoffl.mybot.gateway.device.AdbPreviewEvent
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.PreviewSurfaceGateway
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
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
    data class Active(
        val width: Int,
        val height: Int,
        val connectionGeneration: Long,
    ) : VirtualScreenPreviewState
}

fun reconcileVirtualScreenPreview(
    current: VirtualScreenPreviewState,
    connection: AdbConnectionState,
): VirtualScreenPreviewState = when {
    current is VirtualScreenPreviewState.Hidden -> VirtualScreenPreviewState.Hidden
    connection !is AdbConnectionState.Connected -> VirtualScreenPreviewState.Disconnected
    current is VirtualScreenPreviewState.Active && current.connectionGeneration == connection.generation -> current
    else -> VirtualScreenPreviewState.Inactive
}

class VirtualScreenPreview(
    private val transport: AdbTransport,
    private val connection: AdbConnection,
    private val previewSurface: PreviewSurfaceGateway,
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

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.previewEvents.collect { event ->
                val currentConnection = connection.state.value
                if (currentConnection is AdbConnectionState.Connected && currentConnection.generation == event.connectionGeneration) {
                    stateful.update {
                        if (this is VirtualScreenPreviewState.Hidden) this
                        else when (event) {
                            is AdbPreviewEvent.Inactive -> VirtualScreenPreviewState.Inactive
                            is AdbPreviewEvent.Active -> VirtualScreenPreviewState.Active(
                                width = event.width,
                                height = event.height,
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
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            previewSurface.changes.collect {
                syncSignals.trySend(Unit)
            }
        }
        scope.launch {
            var syncedConnectionGeneration: Long? = null
            var syncedSurfaceGeneration: Long? = null
            var syncedEnabled = false
            for (signal in syncSignals) {
                while (true) {
                    val conn = connection.state.value
                    val surfaceGeneration = previewSurface.currentGeneration()
                    val hasSurface = previewSurface.currentSurface() != null
                    val desiredEnabled = state.value !is VirtualScreenPreviewState.Hidden && hasSurface
                    if (conn !is AdbConnectionState.Connected) {
                        syncedConnectionGeneration = null
                        syncedSurfaceGeneration = null
                        syncedEnabled = false
                        break
                    }
                    if (desiredEnabled) {
                        if (syncedConnectionGeneration == conn.generation && syncedEnabled && syncedSurfaceGeneration == surfaceGeneration) {
                            break
                        }
                        val result = transport.setPreviewEnabled(true)
                        if (result is Result.Success) {
                            syncedConnectionGeneration = conn.generation
                            syncedSurfaceGeneration = surfaceGeneration
                            syncedEnabled = true
                        } else {
                            break
                        }
                    } else {
                        if (syncedConnectionGeneration != conn.generation) {
                            syncedConnectionGeneration = conn.generation
                            syncedSurfaceGeneration = null
                            syncedEnabled = false
                            break
                        }
                        if (!syncedEnabled) {
                            break
                        }
                        val result = transport.setPreviewEnabled(false)
                        if (result is Result.Success) {
                            syncedConnectionGeneration = conn.generation
                            syncedSurfaceGeneration = null
                            syncedEnabled = false
                        } else {
                            break
                        }
                    }
                }
            }
        }
    }

    fun attachSurface(surface: Surface) {
        previewSurface.attach(surface)
    }

    fun detachSurface(surface: Surface) {
        previewSurface.detach(surface)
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
