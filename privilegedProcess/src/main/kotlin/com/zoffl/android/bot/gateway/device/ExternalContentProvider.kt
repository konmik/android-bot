package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.AttributionSource
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.runQuietly
import java.io.Closeable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class ExternalProviderHandle(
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

    suspend fun call(method: String, arg: String?, extras: Bundle): Result<Bundle?, DeviceError> {
        if (closed.get()) return Result.Failure(DeviceError("adb_failed", "Content provider is closed."))
        return invokeProviderCall(method, arg, extras)
    }

    private suspend fun invokeProviderCall(method: String, arg: String?, extras: Bundle): Result<Bundle?, DeviceError> = try {
        val result = callMethod.invoke(provider, attribution, authority, method, arg, extras) as Bundle?
        decodeCallResult(result)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        handleCallException(error)
    }

    private suspend fun handleCallException(error: Exception): Result<Bundle?, DeviceError> =
        if (error is InvocationTargetException) handleInvocationError(error) else mapProviderException(error)

    private suspend fun handleInvocationError(error: InvocationTargetException): Result<Bundle?, DeviceError> {
        val target = error.targetException
        if (target is CancellationException) throw CancellationException(target.message)
        currentCoroutineContext().ensureActive()
        return providerUnavailable(invocationErrorMessage(target, error))
    }

    private suspend fun mapProviderException(error: Exception): Result<Bundle?, DeviceError> {
        currentCoroutineContext().ensureActive()
        return providerUnavailable(error.message)
    }

    private fun invocationErrorMessage(target: Throwable?, error: InvocationTargetException): String? =
        targetMessage(target) ?: error.message

    private fun targetMessage(target: Throwable?): String? = target?.message

    private fun providerUnavailable(message: String?): Result<Bundle?, DeviceError> =
        Result.Failure(DeviceError("adb_failed", message ?: "Content provider is unavailable."))

    private fun decodeCallResult(result: Bundle?): Result<Bundle?, DeviceError> {
        if (result == null || !result.containsKey("error")) return Result.Success(result)
        val message = result.getString("error") ?: "action_failed"
        return Result.Failure(DeviceError(errorCodeFor(message, "adb_failed"), message))
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runQuietly { removeMethod.invoke(manager, authority, token, userId) }
    }
}

@SuppressLint("PrivateApi")
suspend fun openExternalContentProvider(
    authority: String,
    tag: String,
    unavailableMessage: String,
): Result<ExternalProviderHandle, DeviceError> = try {
    val managerInterface = Class.forName("android.app.IActivityManager")
    val manager = ActivityManager::class.java.getMethod("getService").invoke(null)
        ?: return Result.Failure(DeviceError("adb_failed", unavailableMessage))
    acquireExternalProviderHandle(managerInterface, manager, authority, tag, unavailableMessage)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    currentCoroutineContext().ensureActive()
    Result.Failure(DeviceError("adb_failed", error.message ?: unavailableMessage))
}

private fun acquireExternalProviderHandle(
    managerInterface: Class<*>,
    manager: Any,
    authority: String,
    tag: String,
    unavailableMessage: String,
): Result<ExternalProviderHandle, DeviceError> {
    val token = Binder()
    val userId = Process.myUid() / 100000
    val removeMethod = findRemoveProviderMethod(managerInterface)
    val holder = getExternalProviderHolder(managerInterface, manager, authority, userId, token, tag)
        ?: return Result.Failure(DeviceError("adb_failed", unavailableMessage))
    return buildExternalHandleOrRelease(manager, removeMethod, holder, authority, token, userId, unavailableMessage)
}

private fun buildExternalHandleOrRelease(
    manager: Any,
    removeMethod: Method,
    holder: Any,
    authority: String,
    token: IBinder,
    userId: Int,
    unavailableMessage: String,
): Result<ExternalProviderHandle, DeviceError> {
    var handle: ExternalProviderHandle? = null
    try {
        handle = createExternalHandle(manager, removeMethod, holder, authority, token, userId)
        return if (handle != null) Result.Success(handle)
        else Result.Failure(DeviceError("adb_failed", unavailableMessage))
    } finally {
        if (handle == null) runQuietly { removeMethod.invoke(manager, authority, token, userId) }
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
