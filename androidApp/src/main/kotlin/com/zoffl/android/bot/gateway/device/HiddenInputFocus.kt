package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import android.util.Pair
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.SurfaceControl.Transaction
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import java.util.function.Consumer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

@SuppressLint("PrivateApi")
suspend fun renewHiddenInputFocus(
    context: Context,
    displays: HiddenDisplayController,
    owner: String,
    displayId: Int,
    packageName: String,
): Result<Unit, DeviceError> {
    val wrapperClass = Class.forName("android.window.WindowInfosListenerForTest")
    val listenerClass = Class.forName("android.window.WindowInfosListener")
    val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
    val wrapper = wrapperClass.getConstructor().newInstance()
    val consumer = Consumer<Any> { }
    wrapperClass.getMethod("addWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer)
    return try {
        val listener = extractWindowListener(wrapperClass, wrapper)
        renewWindowFocus(displays, owner, listenerClass, listener, displayId, packageName, uid)
    } finally {
        captureResult({}) { wrapperClass.getMethod("removeWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer) }.handleFailure { }
    }
}

private fun extractWindowListener(wrapperClass: Class<*>, wrapper: Any): Any {
    val listenersField = wrapperClass.getDeclaredField("mListeners").apply { isAccessible = true }
    return (listenersField.get(wrapper) as Map<*, *>).values.iterator().next()!!
}

@SuppressLint("PrivateApi")
private suspend fun renewWindowFocus(
    displays: HiddenDisplayController,
    owner: String,
    listenerClass: Class<*>,
    listener: Any,
    displayId: Int,
    packageName: String,
    uid: Int,
): Result<Unit, DeviceError> {
    val windowClass = Class.forName("android.view.InputWindowHandle")
    val selected = awaitInputWindow(displays, owner, listenerClass, listener, displayId, packageName, uid)
        .getOrElse { return Result.Failure(it) }
    val token = windowClass.getField("token").get(selected) as IBinder
    val name = windowClass.getField("name").get(selected) as String
    displays.guardOwner(owner).handleFailure { return Result.Failure(it) }
    removeDisplayInputFocus(displayId)
    return reapplyWindowFocus(displays, owner, listenerClass, listener, windowClass, displayId, packageName, uid, token, name)
}

private suspend fun awaitInputWindow(
    displays: HiddenDisplayController,
    owner: String,
    listenerClass: Class<*>,
    listener: Any,
    displayId: Int,
    packageName: String,
    uid: Int,
): Result<Any, DeviceError> {
    val deadline = SystemClock.uptimeMillis() + 2000
    var latest: Result<Any?, DeviceError> = Result.Success(null)
    while (shouldContinueWindowWait(latest, deadline)) {
        latest = pollInputWindowStep(displays, owner, listenerClass, listener, displayId, packageName, uid)
    }
    return finishInputWindowWait(latest)
}

private fun shouldContinueWindowWait(latest: Result<Any?, DeviceError>, deadline: Long): Boolean =
    isPendingWindowResult(latest) && isBeforeDeadline(deadline)

private fun isBeforeDeadline(deadline: Long): Boolean =
    SystemClock.uptimeMillis() < deadline

private fun isPendingWindowResult(result: Result<Any?, DeviceError>): Boolean =
    result is Result.Success && isNullWindow(result.value)

private fun isNullWindow(value: Any?): Boolean = value == null

private suspend fun pollInputWindowStep(
    displays: HiddenDisplayController,
    owner: String,
    listenerClass: Class<*>,
    listener: Any,
    displayId: Int,
    packageName: String,
    uid: Int,
): Result<Any?, DeviceError> {
    currentCoroutineContext().ensureActive()
    return when (val guarded = displays.guardOwner(owner)) {
        is Result.Failure -> guarded
        is Result.Success -> queryOrDelayInputWindow(listenerClass, listener, displayId, packageName, uid)
    }
}

private suspend fun queryOrDelayInputWindow(
    listenerClass: Class<*>,
    listener: Any,
    displayId: Int,
    packageName: String,
    uid: Int,
): Result<Any?, DeviceError> {
    val found = queryInputWindow(listenerClass, listener, displayId, packageName, uid)
    if (isPendingWindowResult(found)) delay(50.milliseconds)
    return found
}

private fun finishInputWindowWait(latest: Result<Any?, DeviceError>): Result<Any, DeviceError> =
    when (latest) {
        is Result.Failure -> latest
        is Result.Success -> requireFoundWindow(latest.value)
    }

private fun requireFoundWindow(window: Any?): Result<Any, DeviceError> =
    if (window != null) Result.Success(window)
    else Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))

private fun queryInputWindow(
    listenerClass: Class<*>,
    listener: Any,
    displayId: Int,
    packageName: String,
    uid: Int,
): Result<Any?, DeviceError> {
    val state = listenerClass.getMethod("register").invoke(listener) as Pair<*, *>
    return captureResult({ DeviceError("focus_unavailable", it.message ?: "focus_unavailable") }) {
        selectInputWindow(state.first as Array<*>, displayId, packageName, uid)
    }
}

private suspend fun reapplyWindowFocus(
    displays: HiddenDisplayController,
    owner: String,
    listenerClass: Class<*>,
    listener: Any,
    windowClass: Class<*>,
    displayId: Int,
    packageName: String,
    uid: Int,
    token: IBinder,
    name: String,
): Result<Unit, DeviceError> = when (val guarded = displays.guardOwner(owner)) {
    is Result.Failure -> guarded
    is Result.Success -> verifyAndFocusWindow(listenerClass, listener, windowClass, displayId, packageName, uid, token, name)
}

private fun verifyAndFocusWindow(
    listenerClass: Class<*>,
    listener: Any,
    windowClass: Class<*>,
    displayId: Int,
    packageName: String,
    uid: Int,
    token: IBinder,
    name: String,
): Result<Unit, DeviceError> = when (val queried = queryInputWindow(listenerClass, listener, displayId, packageName, uid)) {
    is Result.Failure -> queried
    is Result.Success -> applyFocusIfMatching(queried.value, windowClass, displayId, token, name)
}

private fun applyFocusIfMatching(
    current: Any?,
    windowClass: Class<*>,
    displayId: Int,
    token: IBinder,
    name: String,
): Result<Unit, DeviceError> {
    if (!matchesWindowToken(current, windowClass, token)) {
        return Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))
    }
    setDisplayFocusedWindow(token, name, displayId)
    return Result.Success(Unit)
}

private fun matchesWindowToken(current: Any?, windowClass: Class<*>, token: IBinder): Boolean =
    current != null && token == windowClass.getField("token").get(current)

private fun removeDisplayInputFocus(displayId: Int) {
    val txClass = Transaction::class.java
    txClass.getConstructor().newInstance().use { tx ->
        txClass.getMethod("removeCurrentInputFocus", Int::class.javaPrimitiveType).invoke(tx, displayId)
        txClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(tx, true)
    }
}

private fun setDisplayFocusedWindow(token: IBinder, name: String, displayId: Int) {
    val txClass = Transaction::class.java
    txClass.getConstructor().newInstance().use { tx ->
        txClass.getMethod("setFocusedWindow", IBinder::class.java, String::class.java, Int::class.javaPrimitiveType)
            .invoke(tx, token, name, displayId)
        txClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(tx, true)
    }
}

@SuppressLint("PrivateApi")
fun cancelHiddenGesture(displayId: Int, x: Float, y: Float) {
    val now = SystemClock.uptimeMillis()
    val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, x, y, 0)
    try {
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
        val type = Class.forName("android.hardware.input.InputManagerGlobal")
        type.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType).invoke(type.getMethod("getInstance").invoke(null), event, 2)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    } finally {
        event.recycle()
    }
}
