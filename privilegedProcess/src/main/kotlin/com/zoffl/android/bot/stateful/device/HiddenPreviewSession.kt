package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenPreviewFrame
import com.zoffl.android.bot.gateway.device.HiddenVirtualDisplayGateway
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface HiddenPreviewStatus {
    data object Disabled : HiddenPreviewStatus
    data object Inactive : HiddenPreviewStatus
    data class Active(val width: Int, val height: Int) : HiddenPreviewStatus
    data object Closed : HiddenPreviewStatus
}

class HiddenPreviewSession(
    private val displayGateway: HiddenVirtualDisplayGateway,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(Job() + dispatchers.io)
    private val previewLock = Mutex()
    private val mutableState = MutableStateFlow<HiddenPreviewStatus>(HiddenPreviewStatus.Disabled)
    val state: StateFlow<HiddenPreviewStatus> = mutableState.asStateFlow()

    private var previewJob: Job? = null

    suspend fun setEnabled(enabled: Boolean, appPackage: String): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        previewLock.withLock {
            if (state.value is HiddenPreviewStatus.Closed) return@withLock closedPreviewError()
            cancelPreviewLoopLocked()
            if (!enabled) {
                disablePreviewLocked()
                return@withLock Result.Success(Unit)
            }
            enablePreviewLocked(appPackage)
        }
    }

    suspend fun close() = withContext(NonCancellable + dispatchers.io) {
        val alreadyClosed = previewLock.withLock {
            if (state.value is HiddenPreviewStatus.Closed) return@withLock true
            cancelPreviewLoopLocked()
            mutableState.update { HiddenPreviewStatus.Closed }
            false
        }
        if (alreadyClosed) return@withContext
        scope.cancel()
        displayGateway.closePreview()
    }

    private fun cancelPreviewLoopLocked() {
        previewJob?.cancel()
        previewJob = null
    }

    private suspend fun disablePreviewLocked() {
        displayGateway.closePreview()
        mutableState.update { HiddenPreviewStatus.Disabled }
    }

    private suspend fun enablePreviewLocked(appPackage: String): Result<Unit, DeviceError> {
        mutableState.update { HiddenPreviewStatus.Disabled }
        displayGateway.openPreview(appPackage).handleFailure { return Result.Failure(it) }
        val loop = scope.launch(start = CoroutineStart.LAZY) { runPreviewLoop() }
        previewJob = loop
        loop.start()
        return Result.Success(Unit)
    }

    private suspend fun runPreviewLoop() {
        val loopJob = currentCoroutineContext()[Job]
        try {
            collectPreviewSignals(loopJob)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log { error.message ?: "Hidden preview loop failed." }
            disconnectIfCurrent(loopJob)
        }
    }

    private suspend fun collectPreviewSignals(loopJob: Job?) {
        if (!pumpPreviewFrame(loopJob)) return
        displayGateway.frameSignals.collect { handlePreviewSignal(loopJob) }
    }

    private suspend fun handlePreviewSignal(loopJob: Job?) {
        if (!pumpPreviewFrame(loopJob)) cancelCurrentJob()
    }

    private suspend fun cancelCurrentJob() {
        currentCoroutineContext()[Job]?.cancel()
    }

    private suspend fun pumpPreviewFrame(loopJob: Job?): Boolean {
        val rendered = displayGateway.sendPreviewFrame()
        return previewLock.withLock {
            if (previewJob !== loopJob) return@withLock false
            applyPreviewFrameLocked(rendered)
        }
    }

    private suspend fun applyPreviewFrameLocked(rendered: Result<HiddenPreviewFrame?, DeviceError>): Boolean = when (rendered) {
        is Result.Success -> {
            val status = rendered.value?.let { HiddenPreviewStatus.Active(it.width, it.height) } ?: HiddenPreviewStatus.Inactive
            mutableState.update { status }
            true
        }
        is Result.Failure -> {
            previewJob = null
            disablePreviewLocked()
            false
        }
    }

    private suspend fun disconnectIfCurrent(loopJob: Job?) = withContext(NonCancellable) {
        previewLock.withLock {
            if (previewJob === loopJob) {
                previewJob = null
                disablePreviewLocked()
            }
        }
    }

    private fun closedPreviewError(): Result<Unit, DeviceError> =
        Result.Failure(DeviceError("adb_failed", "Hidden preview session is closed."))
}
