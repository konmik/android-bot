package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import android.util.Pair
import android.view.SurfaceControl.Transaction
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.runQuietly
import java.util.function.Consumer
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@SuppressLint("PrivateApi")
class HiddenInputFocus(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    private data class FocusWindowTarget(val token: IBinder, val name: String)

    private class WindowListenerSession(
        val uid: Int,
        val listenerClass: Class<*>,
        val listener: Any,
        val windowClass: Class<*>,
    )

    private val sessionMutex = Mutex()

    suspend fun renewDisplayFocus(displayId: Int, packageName: String): Result<Unit, DeviceError> =
        sessionMutex.withLock {
            try {
                currentCoroutineContext().ensureActive()
                val uid = runInterruptible(dispatchers.io) {
                    context.packageManager.getApplicationInfo(packageName, 0).uid
                }
                withRegisteredWindowListener(uid) { session ->
                    renewFocusWithSession(session, displayId, packageName)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val cause = unwrapInvocationTarget(error)
                Result.Failure(DeviceError("focus_unavailable", cause.message ?: cause.toString()))
            }
        }

    private suspend fun withRegisteredWindowListener(
        uid: Int,
        block: suspend (WindowListenerSession) -> Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> {
        val wrapperClass = Class.forName("android.window.WindowInfosListenerForTest")
        val listenerClass = Class.forName("android.window.WindowInfosListener")
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val wrapper = wrapperClass.getConstructor().newInstance()
        val consumer = Consumer<Any> { }
        var registered = false
        return try {
            runInterruptible(dispatchers.io) {
                wrapperClass.getMethod("addWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer)
                registered = true
            }
            val listenersField = wrapperClass.getDeclaredField("mListeners").apply { isAccessible = true }
            val listener = (listenersField.get(wrapper) as Map<*, *>).values.iterator().next()!!
            block(WindowListenerSession(uid, listenerClass, listener, windowClass))
        } finally {
            if (registered) {
                withContext(NonCancellable + dispatchers.io) {
                    runQuietly {
                        wrapperClass.getMethod("removeWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer)
                    }
                }
            }
        }
    }

    private suspend fun renewFocusWithSession(
        session: WindowListenerSession,
        displayId: Int,
        packageName: String,
    ): Result<Unit, DeviceError> {
        val selected = awaitFocusTarget(session, displayId, packageName) ?: return focusUnavailable()
        applySurfaceTransaction { transactionClass, transaction ->
            transactionClass.getMethod("removeCurrentInputFocus", Int::class.javaPrimitiveType)
                .invoke(transaction, displayId)
        }
        val verified = queryFocusTarget(session, displayId, packageName) ?: return focusUnavailable()
        if (verified.token != selected.token) return focusUnavailable()
        applySurfaceTransaction { transactionClass, transaction ->
            transactionClass.getMethod("setFocusedWindow", IBinder::class.java, String::class.java, Int::class.javaPrimitiveType)
                .invoke(transaction, selected.token, selected.name, displayId)
        }
        return Result.Success(Unit)
    }

    private suspend fun awaitFocusTarget(
        session: WindowListenerSession,
        displayId: Int,
        packageName: String,
    ): FocusWindowTarget? {
        val deadline = SystemClock.uptimeMillis() + 2000
        while (SystemClock.uptimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val target = queryFocusTarget(session, displayId, packageName)
            if (target != null) return target
            delay(50.milliseconds)
        }
        return null
    }

    private suspend fun queryFocusTarget(
        session: WindowListenerSession,
        displayId: Int,
        packageName: String,
    ): FocusWindowTarget? = runInterruptible(dispatchers.io) {
        val state = session.listenerClass.getMethod("register").invoke(session.listener) as Pair<*, *>
        val windows = state.first as Array<*>
        val candidates = readWindowCandidates(session.windowClass, windows)
        val index = selectTopmostInputWindowIndex(candidates, displayId, packageName, session.uid)
            ?: return@runInterruptible null
        buildFocusTarget(session.windowClass, windows[index])
    }

    private fun buildFocusTarget(windowClass: Class<*>, selected: Any?): FocusWindowTarget? {
        val token = windowClass.getField("token").get(selected) as? IBinder ?: return null
        return FocusWindowTarget(token, readStringField(windowClass, selected, "name") ?: "")
    }

    private fun readStringField(windowClass: Class<*>, window: Any?, fieldName: String): String? =
        windowClass.getField(fieldName).get(window) as? String

    private fun readWindowCandidates(windowClass: Class<*>, windows: Array<*>): List<InputWindowCandidate> {
        val configClass = Class.forName("android.os.InputConfig")
        val notVisible = configClass.getField("NOT_VISIBLE").getInt(null)
        val notFocusable = configClass.getField("NOT_FOCUSABLE").getInt(null)
        return windows.mapIndexedNotNull { index, raw ->
            raw?.let { toWindowCandidate(windowClass, index, it, notVisible, notFocusable) }
        }
    }

    private fun toWindowCandidate(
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
            visible = config and notVisible == 0,
            focusable = config and notFocusable == 0,
            layoutParamsType = windowClass.getField("layoutParamsType").getInt(window),
            hasToken = windowClass.getField("token").get(window) != null,
            ownerUid = windowClass.getField("ownerUid").getInt(window),
            packageName = readStringField(windowClass, window, "packageName"),
        )
    }

    private fun focusUnavailable(): Result<Unit, DeviceError> =
        Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))

    private suspend fun applySurfaceTransaction(configure: (Class<Transaction>, Transaction) -> Unit) =
        runInterruptible(dispatchers.io) {
            val transactionClass = Transaction::class.java
            transactionClass.getConstructor().newInstance().use { transaction ->
                configure(transactionClass, transaction)
                transactionClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(transaction, true)
            }
        }
}
