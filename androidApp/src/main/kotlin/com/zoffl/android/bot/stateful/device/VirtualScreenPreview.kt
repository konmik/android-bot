package com.zoffl.android.bot.stateful.device

import android.view.Surface
import com.zoffl.android.bot.gateway.device.AdbPreviewEvent
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.PreviewSurfaceGateway
import com.zoffl.android.bot.gateway.device.connectionGeneration
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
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

private data class PreviewSyncState(
    val connectionGeneration: Long? = null,
    val surfaceGeneration: Long? = null,
    val enabled: Boolean = false,
)

private data class PreviewSources(
    val connection: AdbConnectionState,
    val surfaceGeneration: Long,
)

private data class PreviewInternals(
    val preview: VirtualScreenPreviewState,
    val connection: AdbConnectionState,
    val surfaceGeneration: Long,
)

class VirtualScreenPreview(
    private val transport: AdbTransport,
    private val connection: AdbConnection,
    private val previewSurface: PreviewSurfaceGateway,
    dispatchers: AppDispatchers,
) {
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private inner class DerivedPreviewStateFlow : StateFlow<VirtualScreenPreviewState> {
        override val value: VirtualScreenPreviewState get() = internals.state.value.preview
        override val replayCache: List<VirtualScreenPreviewState> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<VirtualScreenPreviewState>): Nothing {
            internals.state.map { it.preview }.distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val internals: Stateful<PreviewInternals> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = PreviewInternals(
            preview = reconcileVirtualScreenPreview(VirtualScreenPreviewState.Hidden, connection.state.value),
            connection = connection.state.value,
            surfaceGeneration = previewSurface.currentGeneration(),
        ),
        reduce = { sources ->
            PreviewInternals(
                preview = reconcileVirtualScreenPreview(preview, sources.connection),
                connection = sources.connection,
                surfaceGeneration = sources.surfaceGeneration,
            )
        },
        combined = combine(
            connection.state,
            previewSurface.changes.onStart { emit(previewSurface.currentGeneration()) },
            ::PreviewSources,
        ),
    )
    val state: StateFlow<VirtualScreenPreviewState> = DerivedPreviewStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.previewEvents.collect { event ->
                val currentConnection = connection.state.value
                if (currentConnection is AdbConnectionState.Connected && currentConnection.generation == event.connectionGeneration) {
                    internals.update {
                        val current = preview
                        if (current is VirtualScreenPreviewState.Hidden || current is VirtualScreenPreviewState.Disconnected) this
                        else copy(preview = previewStateForEvent(event))
                    }
                }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var synced = PreviewSyncState()
            internals.state.map { current ->
                Triple(current.preview !is VirtualScreenPreviewState.Hidden, current.connection, current.surfaceGeneration)
            }.distinctUntilChanged().conflate().collect { [visible, conn, surfaceGeneration] ->
                synced = syncPreviewTransport(synced, visible, conn, surfaceGeneration)
            }
        }
    }

    private fun previewStateForEvent(event: AdbPreviewEvent): VirtualScreenPreviewState = when (event) {
        is AdbPreviewEvent.Inactive -> VirtualScreenPreviewState.Inactive
        is AdbPreviewEvent.Active -> VirtualScreenPreviewState.Active(
            width = event.width,
            height = event.height,
            connectionGeneration = event.connectionGeneration,
        )
    }

    private suspend fun syncPreviewTransport(
        synced: PreviewSyncState,
        visible: Boolean,
        conn: AdbConnectionState,
        surfaceGeneration: Long,
    ): PreviewSyncState {
        if (conn !is AdbConnectionState.Connected) return PreviewSyncState()
        val desiredEnabled = visible && previewSurface.currentSurface() != null
        return if (desiredEnabled) {
            enablePreviewIfNeeded(synced, conn.generation, surfaceGeneration)
        } else {
            disablePreviewIfNeeded(synced, conn.generation)
        }
    }

    private suspend fun enablePreviewIfNeeded(
        synced: PreviewSyncState,
        connectionGeneration: Long,
        surfaceGeneration: Long,
    ): PreviewSyncState {
        if (isPreviewEnabledFor(synced, connectionGeneration, surfaceGeneration)) return synced
        return if (transport.setPreviewEnabled(true) is Result.Success) {
            PreviewSyncState(connectionGeneration, surfaceGeneration, enabled = true)
        } else {
            synced
        }
    }

    private fun isPreviewEnabledFor(
        synced: PreviewSyncState,
        connectionGeneration: Long,
        surfaceGeneration: Long,
    ): Boolean = synced == PreviewSyncState(connectionGeneration, surfaceGeneration, enabled = true)

    private suspend fun disablePreviewIfNeeded(
        synced: PreviewSyncState,
        connectionGeneration: Long,
    ): PreviewSyncState {
        if (synced.connectionGeneration != connectionGeneration) {
            return PreviewSyncState(connectionGeneration, surfaceGeneration = null, enabled = false)
        }
        if (!synced.enabled) return synced
        return if (transport.setPreviewEnabled(false) is Result.Success) {
            PreviewSyncState(connectionGeneration, surfaceGeneration = null, enabled = false)
        } else {
            synced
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
        internals.update {
            val next = if (preview is VirtualScreenPreviewState.Hidden) {
                reconcileVirtualScreenPreview(VirtualScreenPreviewState.Inactive, currentConnection)
            } else {
                VirtualScreenPreviewState.Hidden
            }
            copy(preview = next)
        }
    }

    fun hide() {
        internals.update { copy(preview = VirtualScreenPreviewState.Hidden) }
    }
}
