package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import android.util.Pair
import android.view.SurfaceControl.Transaction
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.runQuietly
import java.util.function.Consumer
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@SuppressLint("PrivateApi")
class HiddenInputFocus(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    private data class FocusWindowTarget(val token: IBinder, val name: String)

    private data class WindowListenerSession(
        val listenerClass: Class<*>,
        val listener: Any,
        val windowClass: Class<*>,
    )

    suspend fun renewDisplayFocus(
        displayId: Int,
        packageName: String,
        verifyOwnership: suspend () -> Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        runFocusOperation {
            val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
            withRegisteredWindowListener { session ->
                renewWithSession(session, displayId, packageName, uid, verifyOwnership)
            }
        }
    }

    private suspend fun <T> runFocusOperation(block: suspend () -> Result<T, DeviceError>): Result<T, DeviceError> = try {
        currentCoroutineContext().ensureActive()
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(focusOperationError(error))
    }

    private fun focusOperationError(error: Exception): DeviceError {
        val cause = unwrapInvocationTarget(error)
        return DeviceError("focus_unavailable", cause.message ?: cause.toString())
    }

    private suspend fun <T> withRegisteredWindowListener(
        block: suspend (WindowListenerSession) -> Result<T, DeviceError>,
    ): Result<T, DeviceError> {
        val wrapperClass = Class.forName("android.window.WindowInfosListenerForTest")
        val listenerClass = Class.forName("android.window.WindowInfosListener")
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val wrapper = wrapperClass.getConstructor().newInstance()
        val consumer = Consumer<Any> { }
        wrapperClass.getMethod("addWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer)
        return try {
            val listener = extractWindowListener(wrapperClass, wrapper)
            block(WindowListenerSession(listenerClass, listener, windowClass))
        } finally {
            runQuietly {
                wrapperClass.getMethod("removeWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer)
            }
        }
    }

    private fun extractWindowListener(wrapperClass: Class<*>, wrapper: Any): Any {
        val listenersField = wrapperClass.getDeclaredField("mListeners").apply { isAccessible = true }
        return (listenersField.get(wrapper) as Map<*, *>).values.iterator().next()!!
    }

    private suspend fun renewWithSession(
        session: WindowListenerSession,
        displayId: Int,
        packageName: String,
        uid: Int,
        verifyOwnership: suspend () -> Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> {
        val selected = awaitFocusTarget(session, displayId, packageName, uid, verifyOwnership)
            .getOrElse { return Result.Failure(it) }
        verifyOwnership().handleFailure { return Result.Failure(it) }
        removeDisplayInputFocus(displayId)
        return reapplyVerifiedFocus(session, displayId, packageName, uid, selected, verifyOwnership)
    }

    private suspend fun awaitFocusTarget(
        session: WindowListenerSession,
        displayId: Int,
        packageName: String,
        uid: Int,
        verifyOwnership: suspend () -> Result<Unit, DeviceError>,
    ): Result<FocusWindowTarget, DeviceError> {
        val deadline = SystemClock.uptimeMillis() + 2000
        var latest: Result<FocusWindowTarget?, DeviceError> = Result.Success(null)
        while (isPendingFocus(latest) && SystemClock.uptimeMillis() < deadline) {
            latest = pollFocusStep(session, displayId, packageName, uid, verifyOwnership)
        }
        return finishFocusWait(latest)
    }

    private fun isPendingFocus(result: Result<FocusWindowTarget?, DeviceError>): Boolean =
        result is Result.Success && result.value == null

    private suspend fun pollFocusStep(
        session: WindowListenerSession,
        displayId: Int,
        packageName: String,
        uid: Int,
        verifyOwnership: suspend () -> Result<Unit, DeviceError>,
    ): Result<FocusWindowTarget?, DeviceError> {
        currentCoroutineContext().ensureActive()
        verifyOwnership().handleFailure { return Result.Failure(it) }
        val found = queryFocusTarget(session, displayId, packageName, uid)
        if (found == null) delay(50.milliseconds)
        return Result.Success(found)
    }

    private fun finishFocusWait(latest: Result<FocusWindowTarget?, DeviceError>): Result<FocusWindowTarget, DeviceError> {
        val target = latest.getOrElse { return Result.Failure(it) }
        return requireFocusTarget(target)
    }

    private fun requireFocusTarget(target: FocusWindowTarget?): Result<FocusWindowTarget, DeviceError> =
        target?.let { Result.Success(it) } ?: focusUnavailable()

    private suspend fun reapplyVerifiedFocus(
        session: WindowListenerSession,
        displayId: Int,
        packageName: String,
        uid: Int,
        selected: FocusWindowTarget,
        verifyOwnership: suspend () -> Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> {
        verifyOwnership().handleFailure { return Result.Failure(it) }
        val current = queryFocusTarget(session, displayId, packageName, uid)
        if (!matchesSelectedTarget(current, selected)) return focusUnavailable()
        setDisplayFocusedWindow(selected.token, selected.name, displayId)
        return Result.Success(Unit)
    }

    private fun matchesSelectedTarget(current: FocusWindowTarget?, selected: FocusWindowTarget): Boolean =
        current != null && current.token == selected.token

    private fun queryFocusTarget(
        session: WindowListenerSession,
        displayId: Int,
        packageName: String,
        uid: Int,
    ): FocusWindowTarget? {
        val state = session.listenerClass.getMethod("register").invoke(session.listener) as Pair<*, *>
        val windows = state.first as Array<*>
        val candidates = readCandidates(session.windowClass, windows)
        val index = selectTopmostInputWindowIndex(candidates, displayId, packageName, uid) ?: return null
        return buildFocusTarget(session.windowClass, windows[index])
    }

    private fun buildFocusTarget(windowClass: Class<*>, selected: Any?): FocusWindowTarget? {
        val token = extractWindowToken(windowClass, selected) ?: return null
        return FocusWindowTarget(token, extractWindowName(windowClass, selected))
    }

    private fun extractWindowToken(windowClass: Class<*>, window: Any?): IBinder? =
        windowClass.getField("token").get(window) as? IBinder

    private fun extractWindowName(windowClass: Class<*>, window: Any?): String =
        readStringField(windowClass, window, "name") ?: ""

    private fun readStringField(windowClass: Class<*>, window: Any?, fieldName: String): String? =
        windowClass.getField(fieldName).get(window) as? String

    private fun readCandidates(windowClass: Class<*>, windows: Array<*>): List<InputWindowCandidate> {
        val configClass = Class.forName("android.os.InputConfig")
        val notVisible = configClass.getField("NOT_VISIBLE").getInt(null)
        val notFocusable = configClass.getField("NOT_FOCUSABLE").getInt(null)
        return windows.mapIndexedNotNull { index, raw ->
            raw?.let { toCandidate(windowClass, index, it, notVisible, notFocusable) }
        }
    }

    private fun toCandidate(
        windowClass: Class<*>,
        index: Int,
        window: Any,
        notVisible: Int,
        notFocusable: Int,
    ): InputWindowCandidate {
        val config = windowClass.getField("inputConfig").getInt(window)
        return InputWindowCandidate(
            index = index,
            displayId = windowClass.getField("displayId").getInt(window),
            visible = isFlagClear(config, notVisible),
            focusable = isFlagClear(config, notFocusable),
            layoutParamsType = windowClass.getField("layoutParamsType").getInt(window),
            hasToken = hasWindowToken(windowClass, window),
            ownerUid = windowClass.getField("ownerUid").getInt(window),
            packageName = readStringField(windowClass, window, "packageName"),
        )
    }

    private fun isFlagClear(flags: Int, mask: Int): Boolean = flags and mask == 0

    private fun hasWindowToken(windowClass: Class<*>, window: Any): Boolean =
        windowClass.getField("token").get(window) != null

    private fun <T> focusUnavailable(): Result<T, DeviceError> =
        Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))

    private fun removeDisplayInputFocus(displayId: Int) = applySurfaceTransaction { transactionClass, transaction ->
        transactionClass.getMethod("removeCurrentInputFocus", Int::class.javaPrimitiveType).invoke(transaction, displayId)
    }

    private fun setDisplayFocusedWindow(token: IBinder, name: String, displayId: Int) = applySurfaceTransaction { transactionClass, transaction ->
        transactionClass.getMethod("setFocusedWindow", IBinder::class.java, String::class.java, Int::class.javaPrimitiveType)
            .invoke(transaction, token, name, displayId)
    }

    private fun applySurfaceTransaction(configure: (Class<Transaction>, Transaction) -> Unit) {
        val transactionClass = Transaction::class.java
        transactionClass.getConstructor().newInstance().use { transaction ->
            configure(transactionClass, transaction)
            transactionClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(transaction, true)
        }
    }
}
