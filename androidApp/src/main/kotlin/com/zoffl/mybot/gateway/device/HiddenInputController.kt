package com.zoffl.mybot.gateway.device

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Pair
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.SurfaceControl.Transaction
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import java.util.function.Consumer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

sealed interface HiddenInputAction {
    data class Swipe(val x: Float, val y: Float, val x2: Float, val y2: Float, val durationMs: Int) : HiddenInputAction
    data class Press(val action: String) : HiddenInputAction
    data class TypeText(val inputOwner: String, val inputLease: String, val inputDeadline: Long, val value: String) : HiddenInputAction
    data class EditorAction(val inputOwner: String, val inputLease: String, val inputDeadline: Long) : HiddenInputAction
}

class HiddenInputController(
    private val context: Context,
    private val tasks: HiddenTasks,
    private val displays: HiddenDisplayController,
    private val shell: HiddenShell,
    private val inputProvider: HiddenInputProviderGateway,
    private val inputMethod: String,
    private val inputProviderUri: Uri,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun perform(
        owner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        action: HiddenInputAction,
    ): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        val isText = action is HiddenInputAction.TypeText || action is HiddenInputAction.EditorAction
        val display = displays.resolveDisplayForInput(owner, expectedGeneration, strictVirtual, expectedGeometry, isText)
            .getOrElse { return@withContext Result.Failure(it) }
        val geom = display.geometry
        when (action) {
            is HiddenInputAction.Swipe -> {
                if (!action.x.isFinite() || !action.y.isFinite() || !action.x2.isFinite() || !action.y2.isFinite() ||
                    action.x < 0 || action.y < 0 || action.x2 < 0 || action.y2 < 0 ||
                    action.x >= geom.screenWidth || action.x2 >= geom.screenWidth ||
                    action.y >= geom.screenHeight || action.y2 >= geom.screenHeight
                ) return@withContext Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
                if (display.isVirtual) displays.guardOwner(owner).handleFailure { return@withContext Result.Failure(it) }
                val performed = shell.command("input", "-d", display.displayId.toString(), "swipe",
                    action.x.toString(), action.y.toString(), action.x2.toString(), action.y2.toString(), action.durationMs.toString())
                if (performed is Result.Failure) { cancelGesture(display.displayId, action.x2, action.y2); return@withContext performed }
            }
            is HiddenInputAction.Press -> {
                if (display.displayId != 0 && action.action != "back") return@withContext Result.Failure(DeviceError("unsupported_action", "unsupported_action"))
                val pressed = if (action.action == "notifications" || action.action == "quick-settings") {
                    shell.command("cmd", "statusbar", if (action.action == "notifications") "expand-notifications" else "expand-settings")
                } else {
                    val key = when (action.action) {
                        "back" -> "4"; "home" -> "3"; "recents" -> "187"
                        else -> return@withContext Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
                    }
                    shell.command("input", "-d", display.displayId.toString(), "keyevent", key)
                }
                pressed.handleFailure { return@withContext Result.Failure(it) }
            }
            is HiddenInputAction.TypeText -> enterText(owner, display, "type", action.inputOwner, action.inputLease, action.inputDeadline, action.value)
                .handleFailure { return@withContext Result.Failure(it) }
            is HiddenInputAction.EditorAction -> enterText(owner, display, "editor-action", action.inputOwner, action.inputLease, action.inputDeadline, null)
                .handleFailure { return@withContext Result.Failure(it) }
        }
        if (display.isVirtual && !(action is HiddenInputAction.Press && action.action == "back")) {
            displays.guardOwner(owner).handleFailure { return@withContext Result.Failure(it) }
        }
        Result.Success(Unit)
    }

    private suspend fun enterText(
        owner: String,
        display: HiddenOwnerDisplay,
        operation: String,
        inputOwner: String,
        inputLease: String,
        inputDeadline: Long,
        value: String?,
    ): Result<Unit, DeviceError> {
        val deviceInput = display.isVirtual && Build.VERSION.SDK_INT >= 35
        val current = if (deviceInput) "" else shell.command("settings", "get", "secure", "default_input_method").getOrElse { return Result.Failure(it) }.trim()
        val previous = if (inputMethod == current && Build.VERSION.SDK_INT >= 35) {
            val saved = shell.command("settings", "get", "secure", "default_device_input_method").getOrElse { return Result.Failure(it) }.trim()
            if (saved.isNotEmpty() && saved != "null") saved else current
        } else current
        val enabled = if (deviceInput) "" else shell.command("settings", "get", "secure", "enabled_input_methods").getOrElse { return Result.Failure(it) }.trim()
        if (!deviceInput) {
            val recovery = Bundle().apply { putString("previous", previous); putString("enabled", enabled) }
            inputProvider.call(inputProviderUri, "prepare", null, recovery).handleFailure { return Result.Failure(it) }
        }
        var restored: Result<Unit, DeviceError> = Result.Success(Unit)
        val result = try {
            runInputLoop(owner, display, deviceInput, current, operation, inputOwner, inputLease, inputDeadline, value)
        } finally {
            if (!deviceInput) {
                withContext(NonCancellable) {
                    val inputResult = restoreInput(previous, enabled)
                    restored = if (inputResult is Result.Failure) inputResult else inputProvider.call(inputProviderUri, "clear", null, Bundle()).map {}
                }
            }
        }
        return if (result is Result.Failure) result else if (restored is Result.Failure) restored else result
    }

    private suspend fun runInputLoop(
        owner: String,
        display: HiddenOwnerDisplay,
        deviceInput: Boolean,
        current: String,
        operation: String,
        inputOwner: String,
        inputLease: String,
        inputDeadline: Long,
        value: String?,
    ): Result<Unit, DeviceError> {
        val focusedPackage = tasks.tasks().getOrElse { return Result.Failure(it) }
            .firstOrNull { it.displayId == display.displayId && it.topPackageName != null }?.topPackageName
            ?: return Result.Failure(DeviceError("not_found", "not_found"))
        val request = Bundle().apply {
            putInt("displayId", display.displayId); putString("package", focusedPackage)
            putString("inputOwner", inputOwner); putString("inputLease", inputLease); putString("operation", "session")
        }
        var previousSession = -1L
        if (!deviceInput) {
            if (inputMethod != current) {
                val before = inputProvider.call(inputProviderUri, "generation", null, Bundle()).getOrElse { return Result.Failure(it) }
                previousSession = before?.getLong("generation", -1) ?: -1
            }
            shell.command("ime", "enable", inputMethod).handleFailure { return Result.Failure(it) }
            if (inputMethod != current) shell.command("ime", "set", inputMethod).handleFailure { return Result.Failure(it) }
        }
        request.putLong("afterSession", previousSession)
        if (display.isVirtual) {
            displays.guardOwner(owner).handleFailure { return Result.Failure(it) }
            val before = inputProvider.call(inputProviderUri, "input", null, request)
            if (before is Result.Failure || before is Result.Success && (before.value == null || before.value.getLong("session", -1) <= previousSession)) {
                renewInputFocus(owner, display.displayId, focusedPackage).handleFailure { return Result.Failure(it) }
            }
        }
        while (SystemClock.uptimeMillis() < inputDeadline) {
            currentCoroutineContext().ensureActive()
            request.putString("operation", "session"); request.remove("session")
            val session = when (val found = inputProvider.call(inputProviderUri, "input", null, request)) {
                is Result.Success -> found.value
                is Result.Failure -> when (found.error.code) {
                    "input_pending", "stale_input" -> null
                    "not_found" -> return Result.Failure(DeviceError("not_found", "Tap an editable input field before entering text"))
                    else -> return found
                }
            }
            if (session != null && session.getLong("session") > previousSession) {
                request.putLong("session", session.getLong("session")); request.putString("operation", operation)
                if (value != null) request.putString("value", value)
                when (val result = inputProvider.call(inputProviderUri, "input", null, request)) {
                    is Result.Success -> return if (result.value != null) Result.Success(Unit) else Result.Failure(DeviceError("action_failed", "action_failed"))
                    is Result.Failure -> if (result.error.code != "stale_input") return result
                }
            }
            delay(50.milliseconds)
        }
        return Result.Failure(DeviceError("cancelled", "The input lease expired before the editor was ready."))
    }

    private suspend fun renewInputFocus(owner: String, displayId: Int, packageName: String): Result<Unit, DeviceError> {
        val wrapperClass = Class.forName("android.window.WindowInfosListenerForTest")
        val listenerClass = Class.forName("android.window.WindowInfosListener")
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
        val wrapper = wrapperClass.getConstructor().newInstance()
        val consumer = Consumer<Any> { }
        wrapperClass.getMethod("addWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer)
        try {
            val listenersField = wrapperClass.getDeclaredField("mListeners").apply { isAccessible = true }
            val listener = (listenersField.get(wrapper) as Map<*, *>).values.iterator().next()
            val deadline = SystemClock.uptimeMillis() + 2000
            var selected: Any? = null
            while (selected == null && SystemClock.uptimeMillis() < deadline) {
                currentCoroutineContext().ensureActive()
                displays.guardOwner(owner).handleFailure { return Result.Failure(it) }
                val state = listenerClass.getMethod("register").invoke(listener) as Pair<*, *>
                selected = captureResult({ DeviceError("focus_unavailable", it.message ?: "focus_unavailable") }) {
                    selectInputWindow(state.first as Array<*>, displayId, packageName, uid)
                }.getOrElse { return Result.Failure(it) }
                if (selected == null) delay(50.milliseconds)
            }
            if (selected == null) return Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))
            val token = windowClass.getField("token").get(selected) as IBinder
            val name = windowClass.getField("name").get(selected) as String
            val txClass = Transaction::class.java
            displays.guardOwner(owner).handleFailure { return Result.Failure(it) }
            txClass.getConstructor().newInstance().use { tx ->
                txClass.getMethod("removeCurrentInputFocus", Int::class.javaPrimitiveType).invoke(tx, displayId)
                txClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(tx, true)
            }
            displays.guardOwner(owner).handleFailure { return Result.Failure(it) }
            val state = listenerClass.getMethod("register").invoke(listener) as Pair<*, *>
            val current = captureResult({ DeviceError("focus_unavailable", it.message ?: "focus_unavailable") }) {
                selectInputWindow(state.first as Array<*>, displayId, packageName, uid)
            }.getOrElse { return Result.Failure(it) }
            if (current == null || token != windowClass.getField("token").get(current)) return Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))
            txClass.getConstructor().newInstance().use { tx ->
                txClass.getMethod("setFocusedWindow", IBinder::class.java, String::class.java, Int::class.javaPrimitiveType).invoke(tx, token, name, displayId)
                txClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(tx, true)
            }
        } finally {
            captureResult({}) { wrapperClass.getMethod("removeWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer) }.handleFailure { }
        }
        return Result.Success(Unit)
    }

    suspend fun recoverInput(): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        val saved = inputProvider.call(inputProviderUri, "recovery", null, Bundle()).getOrElse { return@withContext Result.Failure(it) }
            ?: return@withContext Result.Success(Unit)
        val previous = saved.getString("previous", "").orEmpty()
        val enabled = saved.getString("enabled", "").orEmpty()
        if (previous.isNotEmpty()) {
            if (inputMethod == shell.command("settings", "get", "secure", "default_input_method").getOrElse { return@withContext Result.Failure(it) }.trim()) {
                restoreInput(previous, enabled).handleFailure { return@withContext Result.Failure(it) }
            } else if (!enabled.split(":").contains(inputMethod)) {
                shell.command("ime", "disable", inputMethod).handleFailure { return@withContext Result.Failure(it) }
            }
        }
        inputProvider.call(inputProviderUri, "clear", null, Bundle()).handleFailure { return@withContext Result.Failure(it) }
        Result.Success(Unit)
    }

    private suspend fun restoreInput(previous: String, enabled: String): Result<Unit, DeviceError> {
        if (previous.isNotEmpty() && previous != "null" && inputMethod == shell.command("settings", "get", "secure", "default_input_method").getOrElse { return Result.Failure(it) }.trim()) {
            shell.command("ime", "set", previous).handleFailure { return Result.Failure(it) }
        }
        if (!enabled.split(":").contains(inputMethod)) shell.command("ime", "disable", inputMethod).handleFailure { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private fun cancelGesture(displayId: Int, x: Float, y: Float) {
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
}
