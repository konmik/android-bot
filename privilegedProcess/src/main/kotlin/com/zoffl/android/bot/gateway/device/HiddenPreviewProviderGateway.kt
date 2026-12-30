package com.zoffl.android.bot.gateway.device

import android.hardware.HardwareBuffer
import android.os.Bundle
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class HiddenPreviewProviderGateway(private val dispatchers: AppDispatchers) {
    private val previewLock = Mutex()
    private var previewHandle: ExternalProviderHandle? = null

    suspend fun open(appPackage: String): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        previewLock.withLock {
            currentCoroutineContext().ensureActive()
            closeHandleLocked()
            val acquired = openExternalContentProvider(
                authority = "$appPackage.preview-frame",
                tag = "com.zoffl.android.bot.preview",
                unavailableMessage = "Preview provider is unavailable.",
            ).getOrElse { return@withLock Result.Failure(it) }
            if (!currentCoroutineContext().isActive) {
                acquired.close()
                currentCoroutineContext().ensureActive()
            }
            previewHandle = acquired
            Result.Success(Unit)
        }
    }

    suspend fun sendBuffer(buffer: HardwareBuffer): Result<Boolean, DeviceError> = withContext(dispatchers.io) {
        previewLock.withLock {
            currentCoroutineContext().ensureActive()
            val handle = previewHandle
                ?: return@withLock Result.Failure(DeviceError("adb_failed", "Preview provider is closed."))
            val extras = Bundle().apply { putParcelable("buffer", buffer) }
            finishSendLocked(handle.call("preview-frame", null, extras))
        }
    }

    suspend fun close() {
        withContext(NonCancellable + dispatchers.io) {
            previewLock.withLock { closeHandleLocked() }
        }
    }

    private fun closeHandleLocked() {
        val old = previewHandle
        previewHandle = null
        old?.close()
    }

    private fun finishSendLocked(result: Result<Bundle?, DeviceError>): Result<Boolean, DeviceError> = when (result) {
        is Result.Success -> Result.Success(result.value?.getBoolean("rendered", false) ?: false)
        is Result.Failure -> {
            closeHandleLocked()
            result
        }
    }
}
