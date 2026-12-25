package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.Channel

class HiddenPreviewCoordinator(
    private val emitEvent: (HiddenPreviewEvent) -> Unit,
) : Closeable {
    private val previewSignals = Channel<Unit>(Channel.CONFLATED)
    private val previewSinkLock = Any()
    @Volatile private var previewSink: PreviewFrameSink? = null
    @Volatile private var previewTarget: HiddenDisplayTarget? = null
    private val previewEpoch = AtomicLong(0L)

    private class PreviewLoopState {
        var lastEpoch: Long = -1L
        var lastEvent: HiddenPreviewEvent? = null
    }

    suspend fun runLoop() {
        val state = PreviewLoopState()
        for (signal in previewSignals) {
            processPreviewSignal(state)
        }
    }

    fun setSink(sink: PreviewFrameSink?) {
        val previous = synchronized(previewSinkLock) {
            val existing = previewSink
            previewSink = sink
            existing
        }
        if (previous != null && previous !== sink) {
            captureResult({}) { previous.close() }.handleFailure { }
        }
        if (sink != null) {
            previewEpoch.incrementAndGet()
            previewSignals.trySend(Unit)
        }
    }

    fun setTarget(target: HiddenDisplayTarget?) {
        previewTarget = target
    }

    fun notifyFrame() {
        if (previewSink != null) previewSignals.trySend(Unit)
    }

    override fun close() {
        val oldSink = synchronized(previewSinkLock) {
            val existing = previewSink
            previewSink = null
            existing
        }
        previewTarget = null
        previewSignals.close()
        oldSink?.let { captureResult({}) { it.close() }.handleFailure { } }
    }

    private fun processPreviewSignal(state: PreviewLoopState) {
        if (previewSink == null) {
            state.lastEvent = null
            return
        }
        syncPreviewEpoch(state)
        val current = previewTarget
        if (current == null) {
            emitPreviewEvent(state, HiddenPreviewEvent.Inactive)
            return
        }
        val next = nextPreviewEvent(current)
        if (previewSink != null) emitPreviewEvent(state, next)
    }

    private fun syncPreviewEpoch(state: PreviewLoopState) {
        val epoch = previewEpoch.get()
        if (epoch != state.lastEpoch) {
            state.lastEpoch = epoch
            state.lastEvent = null
        }
    }

    private fun nextPreviewEvent(current: HiddenDisplayTarget): HiddenPreviewEvent {
        val rendered = renderPreview(current)
        return if (rendered != null) HiddenPreviewEvent.Active(rendered.first, rendered.second)
        else HiddenPreviewEvent.Inactive
    }

    private fun emitPreviewEvent(state: PreviewLoopState, event: HiddenPreviewEvent) {
        if (state.lastEvent != event) {
            emitEvent(event)
            state.lastEvent = event
        }
    }

    private fun renderPreview(current: HiddenDisplayTarget): Pair<Int, Int>? = synchronized(previewSinkLock) {
        val sink = previewSink ?: return null
        val rendered = current.renderToSink(sink)
        if (rendered.second == PreviewRenderOutcome.Disconnected) {
            previewSink = null
            captureResult({}) { sink.close() }.handleFailure { }
            return null
        }
        if (rendered.second == PreviewRenderOutcome.Rendered) rendered.first else null
    }
}
