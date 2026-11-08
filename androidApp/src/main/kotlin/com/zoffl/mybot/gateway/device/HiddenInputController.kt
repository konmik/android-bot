package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import androidx.core.net.toUri
import org.json.JSONObject
import android.os.Build
import android.os.SystemClock
import java.util.function.Consumer
import android.util.Pair
import android.view.MotionEvent
import android.view.InputDevice
import android.view.InputEvent
import com.zoffl.mybot.service.device.AdbInputMethod
import com.zoffl.mybot.stateful.device.HiddenTarget

class HiddenInputController(
    private val context: Context,
    private val tasks: HiddenTasks,
    private val displays: HiddenDisplayController,
    packageName: String,
    private val runShell: (Array<out String>) -> Result<String, DeviceError> = { HiddenShell.command(*it) },
) {
    private val inputMethod = ComponentName(packageName, "com.zoffl.mybot.service.device.AdbInputMethod").flattenToShortString()
    private val inputProvider = "content://${packageName}.adb-input".toUri()

    fun preservingFocus(request: JSONObject, action: () -> Result<JSONObject, DeviceError>): Result<JSONObject, DeviceError> {
        val operation = request.optString("operation")
        if (operation != "launch" && operation != "type" && operation != "editor-action") return action()
        val previous = focusedRoot().getOrElse { return Result.Failure(it) }
        var restored: Result<Unit, DeviceError> = Result.Success(Unit)
        val result = try {
            val performed = action()
            val target = displays.owned(request.optString("owner"))
            if (performed is Result.Failure && performed.error.code == "display_unavailable" && target != null) {
                displays.guard(target).handleFailure { return Result.Failure(it) }
            }
            performed
        } finally {
            val target = displays.owned(request.optString("owner"))
            if (previous != null && target != null) {
                val saved = Bundle()
                saved.putInt("focusTask", previous.javaClass.getField("taskId").getInt(previous))
                saved.putInt("controlledDisplay", target.state.value.displayId)
                saved.putInt("controlledTask", target.state.value.taskId)
                restored = restoreFocus(saved)
            }
        }
        return if (result is Result.Failure) result else if (restored is Result.Failure) restored else result
    }

    fun perform(target: HiddenTarget?, displayId: Int, operation: String, args: JSONObject?, geometry: JSONObject): Result<Unit, DeviceError> {
        if (operation == "tap" || operation == "long-press" || operation == "swipe") {
            val x = args!!.getDouble("x").toFloat()
            val y = args.getDouble("y").toFloat()
            val x2 = args.optDouble("x2", x.toDouble()).toFloat()
            val y2 = args.optDouble("y2", y.toDouble()).toFloat()
            for (value in floatArrayOf(x, y, x2, y2)) if (!value.isFinite()) return Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
            if (x < 0 || y < 0 || x2 < 0 || y2 < 0 || x >= geometry.getInt("screenWidth") || x2 >= geometry.getInt("screenWidth") || y >= geometry.getInt("screenHeight") || y2 >= geometry.getInt("screenHeight")) return Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
            if (target != null) displays.guard(target).handleFailure { return Result.Failure(it) }
            val performed = command("input", "-d", displayId.toString(), "swipe", x.toString(), y.toString(), x2.toString(), y2.toString(), args.getInt("durationMs").toString())
            if (performed is Result.Failure) {
                cancelGesture(displayId, x2, y2)
                return performed
            }
        } else if (operation == "press") {
            val action = args!!.getString("action")
            if (displayId != 0 && action != "back") return Result.Failure(DeviceError("unsupported_action", "unsupported_action"))
            val pressed = if (action == "notifications" || action == "quick-settings") {
                command("cmd", "statusbar", if (action == "notifications") "expand-notifications" else "expand-settings")
            } else {
                val key = when (action) {
                    "back" -> "4"
                    "home" -> "3"
                    "recents" -> "187"
                    else -> return Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
                }
                command("input", "-d", displayId.toString(), "keyevent", key)
            }
            pressed.handleFailure { return Result.Failure(it) }
        } else if (operation == "type" || operation == "editor-action") input(target, displayId, operation, args!!).handleFailure { return Result.Failure(it) }
        else return Result.Failure(DeviceError("invalid_arguments", "Unknown ADB operation."))
        if (target != null && !(operation == "press" && args!!.optString("action") == "back")) displays.guard(target).handleFailure { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private fun input(target: HiddenTarget?, displayId: Int, operation: String, args: JSONObject): Result<Unit, DeviceError> {
        val deviceInput = target != null && Build.VERSION.SDK_INT >= 35
        val component = inputMethod
        val current = if (deviceInput) "" else command("settings", "get", "secure", "default_input_method").getOrElse { return Result.Failure(it) }.trim()
        val previous = if (component == current && Build.VERSION.SDK_INT >= 35) {
            val saved = command("settings", "get", "secure", "default_device_input_method").getOrElse { return Result.Failure(it) }.trim()
            if (saved.isNotEmpty() && saved != "null") saved else current
        } else current
        val enabled = if (deviceInput) "" else command("settings", "get", "secure", "enabled_input_methods").getOrElse { return Result.Failure(it) }.trim()
        val uri = inputProvider
        val recovery = Bundle()
        recovery.putString("previous", previous)
        recovery.putString("enabled", enabled)
        if (target != null) {
            val focused = focusedRoot().getOrElse { return Result.Failure(it) }
                ?: return Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))
            recovery.putInt("focusTask", focused.javaClass.getField("taskId").getInt(focused))
            recovery.putInt("controlledDisplay", displayId)
            recovery.putInt("controlledTask", target.state.value.taskId)
        }
        callInputProvider(uri, "prepare", null, recovery).handleFailure { return Result.Failure(it) }
        fun enterInput(): Result<Unit, DeviceError> {
            var focusedPackage: String? = null
            for (task in tasks.tasks().getOrElse { return Result.Failure(it) }) {
                if (tasks.displayId(task).getOrElse { return Result.Failure(it) } == displayId && task.topActivity != null) {
                    focusedPackage = task.topActivity!!.packageName
                    break
                }
            }
            if (focusedPackage == null) return Result.Failure(DeviceError("not_found", "not_found"))
            val request = Bundle()
            request.putInt("displayId", displayId)
            request.putString("package", focusedPackage)
            request.putString("inputOwner", args.getString("inputOwner"))
            request.putString("inputLease", args.getString("inputLease"))
            request.putString("operation", "session")
            var previousSession = -1L
            if (!deviceInput) {
                if (component != current) {
                    val before = callInputProvider(uri, "generation", null, Bundle()).getOrElse { return Result.Failure(it) }
                    previousSession = before?.getLong("generation", -1) ?: -1
                }
                command("ime", "enable", component).handleFailure { return Result.Failure(it) }
                if (component != current) command("ime", "set", component).handleFailure { return Result.Failure(it) }
            }
            request.putLong("afterSession", previousSession)
            if (target != null) {
                displays.guard(target).handleFailure { return Result.Failure(it) }
                Class.forName("android.app.IActivityTaskManager").getMethod("setFocusedTask", Int::class.javaPrimitiveType).invoke(tasks.service, target.state.value.taskId)
                val focusDeadline = SystemClock.uptimeMillis() + 2000
                while (focusedDisplay().getOrElse { return Result.Failure(it) } != displayId && SystemClock.uptimeMillis() < focusDeadline) {
                    displays.guard(target).handleFailure { return Result.Failure(it) }
                    Thread.sleep(50)
                }
                if (focusedDisplay().getOrElse { return Result.Failure(it) } != displayId) return Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))
                val before = callInputProvider(uri, "input", null, request)
                if (before is Result.Failure || before is Result.Success && (before.value == null || before.value.getLong("session", -1) <= previousSession)) {
                    renewInputFocus(target, focusedPackage).handleFailure { return Result.Failure(it) }
                }
            }
            val deadline = args.getLong("inputDeadline")
            while (SystemClock.uptimeMillis() < deadline) {
                request.putString("operation", "session")
                request.remove("session")
                val session = when (val found = callInputProvider(uri, "input", null, request)) {
                    is Result.Success -> found.value
                    is Result.Failure -> when (found.error.code) {
                        "input_pending", "stale_input" -> null
                        "not_found" -> return Result.Failure(DeviceError("not_found", "Tap an editable input field before entering text"))
                        else -> return found
                    }
                }
                if (session != null && session.getLong("session") > previousSession) {
                    request.putLong("session", session.getLong("session"))
                    request.putString("operation", operation)
                    if (args.has("value")) request.putString("value", args.getString("value"))
                    when (val result = callInputProvider(uri, "input", null, request)) {
                        is Result.Success -> return if (result.value != null) Result.Success(Unit) else Result.Failure(DeviceError("action_failed", "action_failed"))
                        is Result.Failure -> if (result.error.code != "stale_input") return result
                    }
                }
                Thread.sleep(50)
            }
            return Result.Failure(DeviceError("cancelled", "The input lease expired before the editor was ready."))
        }
        var restored: Result<Unit, DeviceError>
        val result = try { enterInput() }
        finally {
            Thread.interrupted()
            val inputResult = if (!deviceInput) restoreInput(uri, previous, enabled) else Result.Success(Unit)
            val focusResult = restoreFocus(recovery)
            restored = when {
                inputResult is Result.Failure -> inputResult
                focusResult is Result.Failure -> focusResult
                else -> callInputProvider(uri, "clear", null, Bundle()).map {}
            }
        }
        return if (result is Result.Failure) result else if (restored is Result.Failure) restored else result
    }

    private fun renewInputFocus(target: HiddenTarget, packageName: String): Result<Unit, DeviceError> {
        val wrapperClass = Class.forName("android.window.WindowInfosListenerForTest")
        val listenerClass = Class.forName("android.window.WindowInfosListener")
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
        val wrapper = wrapperClass.getConstructor().newInstance()
        val consumer = Consumer<Any> { }
        wrapperClass.getMethod("addWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer)
        try {
            val listenersField = wrapperClass.getDeclaredField("mListeners")
            listenersField.isAccessible = true
            val listener = (listenersField.get(wrapper) as Map<*, *>).values.iterator().next()
            val deadline = SystemClock.uptimeMillis() + 2000
            var selected: Any? = null
            while (selected == null && SystemClock.uptimeMillis() < deadline) {
                displays.guard(target).handleFailure { return Result.Failure(it) }
                val state = listenerClass.getMethod("register").invoke(listener) as Pair<*, *>
                selected = selectInputWindow(state.first as Array<*>, target.state.value.displayId, packageName, uid)
                if (selected == null) Thread.sleep(50)
            }
            if (selected == null) return Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))
            val token = windowClass.getField("token").get(selected) as IBinder
            val name = windowClass.getField("name").get(selected) as String
            val transactionClass = Class.forName($$"android.view.SurfaceControl$Transaction")
            displays.guard(target).handleFailure { return Result.Failure(it) }
            (transactionClass.getConstructor().newInstance() as AutoCloseable).use { transaction ->
                transactionClass.getMethod("removeCurrentInputFocus", Int::class.javaPrimitiveType).invoke(transaction, target.state.value.displayId)
                transactionClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(transaction, true)
            }
            displays.guard(target).handleFailure { return Result.Failure(it) }
            val state = listenerClass.getMethod("register").invoke(listener) as Pair<*, *>
            val current = selectInputWindow(state.first as Array<*>, target.state.value.displayId, packageName, uid)
            if (current == null || token != windowClass.getField("token").get(current)) return Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))
            (transactionClass.getConstructor().newInstance() as AutoCloseable).use { transaction ->
                transactionClass.getMethod("setFocusedWindow", IBinder::class.java, String::class.java, Int::class.javaPrimitiveType).invoke(transaction, token, name, target.state.value.displayId)
                transactionClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(transaction, true)
            }
        } finally {
            wrapperClass.getMethod("removeWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer)
        }
        return Result.Success(Unit)
    }

    fun focusedRoot(): Result<Any?, DeviceError> = captureResult({ error -> DeviceError("focus_unavailable", error.message ?: "focus_unavailable") }) {
        Class.forName("android.app.IActivityTaskManager").getMethod("getFocusedRootTaskInfo").invoke(tasks.service)
    }

    private fun focusedDisplay(): Result<Int, DeviceError> {
        val focused = focusedRoot().getOrElse { return Result.Failure(it) } ?: return Result.Success(-1)
        return captureResult({ error -> DeviceError("focus_unavailable", error.message ?: "focus_unavailable") }) { focused.javaClass.getField("displayId").getInt(focused) }
    }

    fun restoreFocus(saved: Bundle): Result<Unit, DeviceError> {
        val previous = saved.getInt("focusTask", -1)
        val controlledDisplay = saved.getInt("controlledDisplay", -1)
        if (previous < 0 || focusedDisplay().getOrElse { return Result.Failure(it) } != controlledDisplay) return Result.Success(Unit)
        for (task in tasks.tasks().getOrElse { return Result.Failure(it) }) {
            if (tasks.displayId(task).getOrElse { return Result.Failure(it) } == controlledDisplay) {
                if (task.taskId == saved.getInt("controlledTask", -1)) {
                    captureResult({ error -> DeviceError("focus_unavailable", error.message ?: "focus_unavailable") }) {
                        Class.forName("android.app.IActivityTaskManager").getMethod("setFocusedRootTask", Int::class.javaPrimitiveType).invoke(tasks.service, previous)
                    }.handleFailure { return Result.Failure(it) }
                }
                return Result.Success(Unit)
            }
        }
        return Result.Success(Unit)
    }

    fun recoverInput(): Result<Unit, DeviceError> {
        val uri = inputProvider
        val saved = callInputProvider(uri, "recovery", null, Bundle()).getOrElse { return Result.Failure(it) } ?: return Result.Success(Unit)
        if (saved.getString("previous", "")!!.isNotEmpty()) {
            if (inputMethod == command("settings", "get", "secure", "default_input_method").getOrElse { return Result.Failure(it) }.trim()) {
                restoreInput(uri, saved.getString("previous")!!, saved.getString("enabled", "")!!).handleFailure { return Result.Failure(it) }
            } else if (!saved.getString("enabled", "")!!.split(":").contains(inputMethod)) {
                command("ime", "disable", inputMethod).handleFailure { return Result.Failure(it) }
            }
        }
        restoreFocus(saved).handleFailure { return Result.Failure(it) }
        callInputProvider(uri, "clear", null, Bundle()).handleFailure { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private fun restoreInput(uri: Uri, previous: String, enabled: String): Result<Unit, DeviceError> {
        if (previous.isNotEmpty() && previous != "null" && inputMethod == command("settings", "get", "secure", "default_input_method").getOrElse { return Result.Failure(it) }.trim()) {
            command("ime", "set", previous).handleFailure { return Result.Failure(it) }
        }
        if (!enabled.split(":").contains(inputMethod)) command("ime", "disable", inputMethod).handleFailure { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private fun command(vararg arguments: String): Result<String, DeviceError> = runShell(arguments)

    private fun cancelGesture(displayId: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
            val type = Class.forName("android.hardware.input.InputManagerGlobal")
            type.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType).invoke(type.getMethod("getInstance").invoke(null), event, 2)
        } catch (ignored: Exception) {
        } finally {
            event.recycle()
        }
    }

}
