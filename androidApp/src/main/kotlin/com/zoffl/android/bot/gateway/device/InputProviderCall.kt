package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.AttributionSource
import android.hardware.HardwareBuffer
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import java.io.Closeable
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

class HiddenInputProviderGateway(private val ioDispatcher: CoroutineDispatcher) {
    suspend fun openPreviewSession(uri: Uri): Result<PreviewFrameSink, DeviceError> = withContext(ioDispatcher) {
        openProvider(uri, "com.zoffl.android.bot.preview").map { handle ->
            object : PreviewFrameSink {
                override fun sendFrame(buffer: HardwareBuffer): PreviewRenderOutcome {
                    val extras = Bundle().apply { putParcelable("buffer", buffer) }
                    return frameRenderOutcome(handle.call("preview-frame", null, extras))
                }

                override fun close() {
                    handle.close()
                }
            }
        }
    }

    suspend fun call(uri: Uri, method: String, arg: String?, extras: Bundle): Result<Bundle?, DeviceError> = withContext(ioDispatcher) {
        openProvider(uri, "com.zoffl.android.bot.input").flatMap { handle ->
            handle.use { it.call(method, arg, extras) }
        }
    }

    @SuppressLint("PrivateApi")
    private fun openProvider(uri: Uri, tag: String): Result<ExternalProviderHandle, DeviceError> = try {
        val authority = uri.authority ?: return providerUnavailable()
        val managerInterface = Class.forName("android.app.IActivityManager")
        val manager = ActivityManager::class.java.getMethod("getService").invoke(null)
            ?: return providerUnavailable()
        acquireProviderHandle(managerInterface, manager, authority, tag)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(DeviceError("adb_failed", error.message ?: "Input provider is unavailable."))
    }

    private fun acquireProviderHandle(
        managerInterface: Class<*>,
        manager: Any,
        authority: String,
        tag: String,
    ): Result<ExternalProviderHandle, DeviceError> {
        val token = Binder()
        val userId = Process.myUid() / 100000
        val removeMethod = findRemoveProviderMethod(managerInterface)
        val holder = getExternalProviderHolder(managerInterface, manager, authority, userId, token, tag)
            ?: return providerUnavailable()
        return buildHandleOrRelease(manager, removeMethod, holder, authority, token, userId)
    }

    private fun frameRenderOutcome(result: Result<Bundle?, DeviceError>): PreviewRenderOutcome =
        if (result is Result.Success) renderedOutcome(result.value) else PreviewRenderOutcome.Disconnected

    private fun renderedOutcome(bundle: Bundle?): PreviewRenderOutcome =
        if (bundle != null) renderedFlagOutcome(bundle.getBoolean("rendered", false)) else PreviewRenderOutcome.Skipped

    private fun renderedFlagOutcome(rendered: Boolean): PreviewRenderOutcome =
        if (rendered) PreviewRenderOutcome.Rendered else PreviewRenderOutcome.Skipped

    private fun buildHandleOrRelease(
        manager: Any,
        removeMethod: Method,
        holder: Any,
        authority: String,
        token: IBinder,
        userId: Int,
    ): Result<ExternalProviderHandle, DeviceError> {
        var handle: ExternalProviderHandle? = null
        try {
            handle = createExternalHandle(manager, removeMethod, holder, authority, token, userId)
            return finishHandleOrRelease(handle)
        } finally {
            releaseProviderIfNull(handle, manager, removeMethod, authority, token, userId)
        }
    }

    private fun createExternalHandle(
        manager: Any,
        removeMethod: Method,
        holder: Any,
        authority: String,
        token: IBinder,
        userId: Int,
    ): ExternalProviderHandle? {
        val provider = holder.javaClass.getField("provider").get(holder) ?: return null
        val callMethod = findContentProviderCallMethod()
        val attribution = AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
        return ExternalProviderHandle(manager, removeMethod, provider, callMethod, attribution, authority, token, userId)
    }

    private fun finishHandleOrRelease(handle: ExternalProviderHandle?): Result<ExternalProviderHandle, DeviceError> =
        if (handle != null) Result.Success(handle) else providerUnavailable()

    private fun releaseProviderIfNull(
        handle: ExternalProviderHandle?,
        manager: Any,
        removeMethod: Method,
        authority: String,
        token: IBinder,
        userId: Int,
    ) {
        if (handle == null) releaseExternalProvider(manager, removeMethod, authority, token, userId)
    }

    private fun releaseExternalProvider(
        manager: Any,
        removeMethod: Method,
        authority: String,
        token: IBinder,
        userId: Int,
    ) {
        try {
            removeMethod.invoke(manager, authority, token, userId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    private fun findRemoveProviderMethod(managerInterface: Class<*>): Method = managerInterface.getMethod(
        "removeContentProviderExternalAsUser",
        String::class.java,
        IBinder::class.java,
        Int::class.javaPrimitiveType,
    )

    private fun getExternalProviderHolder(
        managerInterface: Class<*>,
        manager: Any,
        authority: String,
        userId: Int,
        token: IBinder,
        tag: String,
    ): Any? = managerInterface.getMethod(
        "getContentProviderExternal",
        String::class.java,
        Int::class.javaPrimitiveType,
        IBinder::class.java,
        String::class.java,
    ).invoke(manager, authority, userId, token, tag)

    @SuppressLint("PrivateApi")
    private fun findContentProviderCallMethod(): Method = Class.forName("android.content.IContentProvider").getMethod(
        "call",
        AttributionSource::class.java,
        String::class.java,
        String::class.java,
        String::class.java,
        Bundle::class.java,
    )

    private fun providerUnavailable(): Result<ExternalProviderHandle, DeviceError> =
        Result.Failure(DeviceError("adb_failed", "Input provider is unavailable."))

    private class ExternalProviderHandle(
        private val manager: Any,
        private val removeMethod: Method,
        private val provider: Any,
        private val callMethod: Method,
        private val attribution: AttributionSource,
        private val authority: String,
        private val token: IBinder,
        private val userId: Int,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        fun call(method: String, arg: String?, extras: Bundle): Result<Bundle?, DeviceError> {
            if (closed.get()) return Result.Failure(DeviceError("adb_failed", "Input provider is closed."))
            return try {
                val result = callMethod.invoke(provider, attribution, authority, method, arg, extras) as Bundle?
                decodeCallResult(result)
            } catch (error: Exception) {
                Result.Failure(DeviceError("adb_failed", error.message ?: "Input provider is unavailable."))
            }
        }

        private fun decodeCallResult(result: Bundle?): Result<Bundle?, DeviceError> {
            if (result == null || !result.containsKey("error")) return Result.Success(result)
            val message = result.getString("error") ?: "action_failed"
            return Result.Failure(DeviceError(errorCodeFor(message), message))
        }

        private fun errorCodeFor(message: String): String =
            if (message.matches(Regex("[a-z_]+"))) message else "adb_failed"

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            captureResult({}) {
                removeMethod.invoke(manager, authority, token, userId)
            }.handleFailure { }
        }
    }
}
