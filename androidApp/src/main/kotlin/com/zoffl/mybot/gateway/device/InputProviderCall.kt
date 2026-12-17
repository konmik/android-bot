package com.zoffl.mybot.gateway.device

import android.app.ActivityManager
import android.content.AttributionSource
import android.hardware.HardwareBuffer
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import java.io.Closeable
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

class HiddenInputProviderGateway(private val ioDispatcher: CoroutineDispatcher) {
    suspend fun openPreviewSession(uri: Uri): Result<PreviewFrameSink, DeviceError> = withContext(ioDispatcher) {
        openProvider(uri, "mybot-preview").map { handle ->
            object : PreviewFrameSink {
                override fun sendFrame(buffer: HardwareBuffer): PreviewRenderOutcome {
                    val extras = Bundle().apply { putParcelable("buffer", buffer) }
                    return when (val result = handle.call("preview-frame", null, extras)) {
                        is Result.Success -> if (result.value?.getBoolean("rendered", false) == true) {
                            PreviewRenderOutcome.Rendered
                        } else {
                            PreviewRenderOutcome.Skipped
                        }
                        is Result.Failure -> PreviewRenderOutcome.Disconnected
                    }
                }

                override fun close() {
                    handle.close()
                }
            }
        }
    }

    suspend fun call(uri: Uri, method: String, arg: String?, extras: Bundle): Result<Bundle?, DeviceError> = withContext(ioDispatcher) {
        openProvider(uri, "mybot-input").flatMap { handle ->
            handle.use { it.call(method, arg, extras) }
        }
    }

    private fun openProvider(uri: Uri, tag: String): Result<ExternalProviderHandle, DeviceError> {
        var manager: Any? = null
        var removeMethod: Method? = null
        var authority: String? = null
        val token = Binder()
        val userId = Process.myUid() / 100000
        var acquired = false
        var handedOff = false
        return try {
            authority = uri.authority
                ?: return Result.Failure(DeviceError("adb_failed", "Input provider is unavailable."))
            val managerInterface = Class.forName("android.app.IActivityManager")
            manager = ActivityManager::class.java.getMethod("getService").invoke(null)
                ?: return Result.Failure(DeviceError("adb_failed", "Input provider is unavailable."))
            removeMethod = managerInterface.getMethod(
                "removeContentProviderExternalAsUser",
                String::class.java,
                IBinder::class.java,
                Int::class.javaPrimitiveType,
            )
            val holder = managerInterface.getMethod(
                "getContentProviderExternal",
                String::class.java,
                Int::class.javaPrimitiveType,
                IBinder::class.java,
                String::class.java,
            ).invoke(manager, authority, userId, token, tag)
                ?: return Result.Failure(DeviceError("adb_failed", "Input provider is unavailable."))
            acquired = true
            val provider = holder.javaClass.getField("provider").get(holder)
                ?: return Result.Failure(DeviceError("adb_failed", "Input provider is unavailable."))
            val callMethod = Class.forName("android.content.IContentProvider").getMethod(
                "call",
                AttributionSource::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                Bundle::class.java,
            )
            val attribution = AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
            handedOff = true
            Result.Success(ExternalProviderHandle(manager, removeMethod, provider, callMethod, attribution, authority, token, userId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(DeviceError("adb_failed", error.message ?: "Input provider is unavailable."))
        } finally {
            if (acquired && !handedOff) {
                captureResult({}) {
                    removeMethod?.invoke(manager, authority, token, userId)
                }.handleFailure { }
            }
        }
    }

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
                if (result?.containsKey("error") == true) {
                    val message = result.getString("error") ?: "action_failed"
                    val code = if (message.matches(Regex("[a-z_]+"))) message else "adb_failed"
                    Result.Failure(DeviceError(code, message))
                } else {
                    Result.Success(result)
                }
            } catch (error: Exception) {
                Result.Failure(DeviceError("adb_failed", error.message ?: "Input provider is unavailable."))
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            captureResult({}) {
                removeMethod.invoke(manager, authority, token, userId)
            }.handleFailure { }
        }
    }
}
