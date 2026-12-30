package com.zoffl.android.bot.stateful.device

import android.view.Surface
import com.zoffl.android.bot.gateway.device.AdbPreviewEvent
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.PreviewSurfaceGateway
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

sealed interface VirtualScreenPreviewState {
    data object Hidden : VirtualScreenPreviewState
    data object Disconnected : VirtualScreenPreviewState
    data object Inactive : VirtualScreenPreviewState
    data class Active(
        val width: Int,
        val height: Int,
        val connectionGeneration: Long = 0L,
    ) : VirtualScreenPreviewState
}

private data class PreviewSyncState(
    val connectionGeneration: Long? = null,
    val enabled: Boolean = false,
    val surfaceGeneration: Long = 0L,
)

private fun computePreviewState(
    visible: Boolean,
    connection: AdbConnectionState,
    event: AdbPreviewEvent?,
): VirtualScreenPreviewState {
    if (!visible) return VirtualScreenPreviewState.Hidden
    if (connection !is AdbConnectionState.Connected) return VirtualScreenPreviewState.Disconnected
    return computeConnectedPreviewState(connection.generation, event)
}

private fun computeConnectedPreviewState(
    connectionGeneration: Long,
    event: AdbPreviewEvent?,
): VirtualScreenPreviewState = when (event) {
    is AdbPreviewEvent.Active -> VirtualScreenPreviewState.Active(
        width = event.width,
        height = event.height,
        connectionGeneration = connectionGeneration,
    )
    AdbPreviewEvent.Inactive, null -> VirtualScreenPreviewState.Inactive
}

class VirtualScreenPreview(
    connection: AdbConnection,
    private val transport: AdbTransport,
    private val previewSurface: PreviewSurfaceGateway,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val lock = Any()
    private var visible = false
    private var surfaceAttached = false
    private var surfaceGeneration = 0L
    private var latestConnection: AdbConnectionState = connection.state.value
    private var latestEvent: AdbPreviewEvent? = null
    private val syncTrigger = Channel<Unit>(Channel.CONFLATED)
    private val mutableState = MutableStateFlow(computePreviewState(false, latestConnection, null))
    val state: StateFlow<VirtualScreenPreviewState> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.state.collect(::onConnectionChanged)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.previewEvents.collect(::onPreviewEvent)
        }
        scope.launch(dispatchers.io, start = CoroutineStart.UNDISPATCHED) {
            var synced = PreviewSyncState()
            syncTrigger.receiveAsFlow().collectLatest {
                val target = synchronized(lock) { currentSyncTargetLocked() }
                synced = syncPreviewTransport(synced, target)
            }
        }
    }

    fun toggle() {
        synchronized(lock) {
            visible = !visible
            if (!visible) latestEvent = null
            publishLocked()
        }
        syncTrigger.trySend(Unit)
    }

    fun hide() {
        val changed = synchronized(lock) {
            if (!visible) return@synchronized false
            visible = false
            latestEvent = null
            publishLocked()
            true
        }
        if (changed) syncTrigger.trySend(Unit)
    }

    fun attachSurface(surface: Surface) {
        synchronized(lock) {
            previewSurface.attach(surface)
            surfaceAttached = true
            surfaceGeneration += 1L
        }
        syncTrigger.trySend(Unit)
    }

    fun detachSurface(surface: Surface) {
        synchronized(lock) {
            if (!previewSurface.detach(surface)) return
            surfaceAttached = false
            surfaceGeneration += 1L
        }
        syncTrigger.trySend(Unit)
    }

    private fun onConnectionChanged(next: AdbConnectionState) {
        synchronized(lock) {
            val prevGen = (latestConnection as? AdbConnectionState.Connected)?.generation
            val nextGen = (next as? AdbConnectionState.Connected)?.generation
            if (prevGen != nextGen) latestEvent = null
            latestConnection = next
            publishLocked()
        }
        syncTrigger.trySend(Unit)
    }

    private fun onPreviewEvent(event: AdbPreviewEvent) {
        synchronized(lock) {
            if ((latestConnection !is AdbConnectionState.Connected) or !visible) return
            latestEvent = event
            publishLocked()
        }
    }

    private fun publishLocked() {
        mutableState.value = computePreviewState(visible, latestConnection, latestEvent)
    }

    private fun currentSyncTargetLocked(): PreviewSyncState {
        val conn = latestConnection as? AdbConnectionState.Connected ?: return PreviewSyncState()
        val enabled = visible and surfaceAttached
        return PreviewSyncState(conn.generation, enabled, if (enabled) surfaceGeneration else 0L)
    }

    private suspend fun syncPreviewTransport(
        synced: PreviewSyncState,
        target: PreviewSyncState,
    ): PreviewSyncState {
        val connectionGen = target.connectionGeneration ?: return PreviewSyncState()
        return if (target.enabled) {
            enablePreviewIfNeeded(synced, target)
        } else {
            disablePreviewIfNeeded(synced, connectionGen)
        }
    }

    private suspend fun enablePreviewIfNeeded(
        synced: PreviewSyncState,
        desired: PreviewSyncState,
    ): PreviewSyncState {
        if (synced == desired) return synced
        return if (sendPreviewEnabled(true)) desired else synced
    }

    private suspend fun disablePreviewIfNeeded(
        synced: PreviewSyncState,
        connectionGeneration: Long,
    ): PreviewSyncState {
        val disabled = PreviewSyncState(connectionGeneration, enabled = false, surfaceGeneration = 0L)
        if (synced.connectionGeneration != connectionGeneration) return disabled
        if (!synced.enabled) return synced
        return if (sendPreviewEnabled(false)) disabled else synced
    }

    private suspend fun sendPreviewEnabled(enabled: Boolean): Boolean {
        val result = captureResult("Preview sync failed.") { transport.setPreviewEnabled(enabled) }
        return result.getOrElse { null } is Result.Success
    }
}
