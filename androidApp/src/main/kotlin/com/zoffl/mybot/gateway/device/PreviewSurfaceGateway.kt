package com.zoffl.mybot.gateway.device

import android.view.Surface
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

class PreviewSurfaceGateway {
    private val lock = Any()
    private var current: Surface? = null
    private var generation = 0L
    private val mutableChanges = MutableSharedFlow<Long>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changes: Flow<Long> = mutableChanges.asSharedFlow()

    fun attach(surface: Surface): Long {
        val next = synchronized(lock) {
            current = surface
            generation += 1L
            generation
        }
        mutableChanges.tryEmit(next)
        return next
    }

    fun detach(surface: Surface): Long {
        val changed = synchronized(lock) {
            if (current === surface) {
                current = null
                generation += 1L
                generation to true
            } else {
                generation to false
            }
        }
        if (changed.second) mutableChanges.tryEmit(changed.first)
        return changed.first
    }

    fun currentSurface(): Surface? = synchronized(lock) {
        current?.takeIf { it.isValid }
    }

    fun currentGeneration(): Long = synchronized(lock) {
        generation
    }
}
