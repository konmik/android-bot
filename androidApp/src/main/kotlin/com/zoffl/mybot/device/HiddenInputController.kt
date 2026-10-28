package com.zoffl.mybot.device

import android.app.ActivityManager
import android.content.AttributionSource
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import androidx.core.net.toUri
import org.json.JSONObject

internal class HiddenInputController(
    private val context: Context,
    private val tasks: HiddenTasks,
    private val displays: HiddenDisplayController,
    packageName: String,
) {
    private val inputMethod = ComponentName(packageName, "com.zoffl.mybot.device.AdbInputMethod").flattenToShortString()
    private val inputProvider = "content://${packageName}.adb-input".toUri()

    fun preservingFocus(request: JSONObject, action: () -> JSONObject): JSONObject {
        val operation = request.optString("operation")
        if (operation != "launch" && operation != "type" && operation != "editor-action") return action()
        val previous = focusedRoot()
        try {
            return action()
        } catch (error: Exception) {
            val target = displays.owned(request.optString("owner"))
            if (target != null && error.message == "display_unavailable") displays.guard(target)
            throw error
        } finally {
            val target = displays.owned(request.optString("owner"))
            if (previous != null && target != null) {
                val saved = Bundle()
                saved.putInt("focusTask", previous.javaClass.getField("taskId").getInt(previous))
                saved.putInt("controlledDisplay", target.displayId)
                saved.putInt("controlledTask", target.taskId)
                restoreFocus(saved)
            }
        }
    }

    fun perform(target: HiddenTarget?, displayId: Int, operation: String, args: JSONObject?, geometry: JSONObject) {
        if (operation == "tap" || operation == "long-press" || operation == "swipe") {
            val x = args!!.getDouble("x").toFloat()
            val y = args.getDouble("y").toFloat()
            val x2 = args.optDouble("x2", x.toDouble()).toFloat()
            val y2 = args.optDouble("y2", y.toDouble()).toFloat()
            for (value in floatArrayOf(x, y, x2, y2)) if (!value.isFinite()) throw IllegalArgumentException("invalid_arguments")
            if (x < 0 || y < 0 || x2 < 0 || y2 < 0 || x >= geometry.getInt("screenWidth") || x2 >= geometry.getInt("screenWidth") || y >= geometry.getInt("screenHeight") || y2 >= geometry.getInt("screenHeight")) throw IllegalArgumentException("invalid_arguments")
            if (target != null) displays.guard(target)
            try {
                HiddenShell.command("input", "-d", displayId.toString(), "swipe", x.toString(), y.toString(), x2.toString(), y2.toString(), args.getInt("durationMs").toString())
            } catch (error: Exception) {
                cancelGesture(displayId, x2, y2)
                throw error
            }
        } else if (operation == "press" || operation == "back") {
            val action = if (operation == "back") "back" else args!!.getString("action")
            if (displayId != 0 && action != "back") throw IllegalArgumentException("unsupported_action")
            if (action == "notifications" || action == "quick-settings") HiddenShell.command("cmd", "statusbar", if (action == "notifications") "expand-notifications" else "expand-settings")
            else {
                val key = when (action) {
                    "back" -> "4"
                    "home" -> "3"
                    "recents" -> "187"
                    else -> throw IllegalArgumentException("invalid_arguments")
                }
                HiddenShell.command("input", "-d", displayId.toString(), "keyevent", key)
            }
        } else if (operation == "type" || operation == "editor-action") input(target, displayId, operation, args!!)
        else throw IllegalArgumentException("Unknown ADB operation.")
        if (target != null && !(operation == "back" || operation == "press" && args!!.optString("action") == "back")) displays.guard(target)
    }

    private fun providerCall(uri: Uri, method: String, arg: String?, extras: Bundle): Bundle? {
        val authority = uri.authority
        val userId = android.os.Process.myUid() / 100000
        val token = android.os.Binder()
        val managerInterface = Class.forName("android.app.IActivityManager")
        val manager = ActivityManager::class.java.getMethod("getService").invoke(null)
        val holder = managerInterface.getMethod("getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType, IBinder::class.java, String::class.java)
            .invoke(manager, authority, userId, token, "mybot-input")
            ?: throw IllegalStateException("Input provider is unavailable.")
        try {
            val provider = holder.javaClass.getField("provider").get(holder)
            return Class.forName("android.content.IContentProvider").getMethod("call", AttributionSource::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java)
                .invoke(provider, AttributionSource.Builder(2000).setPackageName("com.android.shell").build(), authority, method, arg, extras) as Bundle?
        } finally {
            managerInterface.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.javaPrimitiveType)
                .invoke(manager, authority, token, userId)
        }
    }

    private fun input(target: HiddenTarget?, displayId: Int, operation: String, args: JSONObject) {
        val deviceInput = target != null && android.os.Build.VERSION.SDK_INT >= 35
        val component = inputMethod
        val current = if (deviceInput) "" else HiddenShell.command("settings", "get", "secure", "default_input_method").trim()
        var previous = current
        if (component == current && android.os.Build.VERSION.SDK_INT >= 35) {
            val saved = HiddenShell.command("settings", "get", "secure", "default_device_input_method").trim()
            if (saved.isNotEmpty() && saved != "null") previous = saved
        }
        val enabled = if (deviceInput) "" else HiddenShell.command("settings", "get", "secure", "enabled_input_methods").trim()
        val uri = inputProvider
        val recovery = Bundle()
        recovery.putString("previous", previous)
        recovery.putString("enabled", enabled)
        if (target != null) {
            val focused = focusedRoot() ?: throw IllegalStateException("focus_unavailable")
            recovery.putInt("focusTask", focused.javaClass.getField("taskId").getInt(focused))
            recovery.putInt("controlledDisplay", displayId)
            recovery.putInt("controlledTask", target.taskId)
        }
        providerCall(uri, "prepare", null, recovery)
        var focusedPackage: String? = null
        for (task in tasks.tasks()) {
            if (tasks.displayId(task) == displayId && task.topActivity != null) {
                focusedPackage = task.topActivity!!.packageName
                break
            }
        }
        if (focusedPackage == null) throw IllegalStateException("not_found")
        try {
            val request = Bundle()
            request.putInt("displayId", displayId)
            request.putString("package", focusedPackage)
            request.putString("operation", "session")
            var previousSession = -1L
            if (!deviceInput) {
                if (component != current) {
                    val before = providerCall(uri, "generation", null, Bundle())
                    previousSession = before?.getLong("generation", -1) ?: -1
                }
                HiddenShell.command("ime", "enable", component)
                if (component != current) HiddenShell.command("ime", "set", component)
            }
            if (target != null) {
                displays.guard(target)
                Class.forName("android.app.IActivityTaskManager").getMethod("setFocusedTask", Int::class.javaPrimitiveType).invoke(tasks.service, target.taskId)
                val focusDeadline = android.os.SystemClock.uptimeMillis() + 2000
                while (focusedDisplay() != displayId && android.os.SystemClock.uptimeMillis() < focusDeadline) {
                    displays.guard(target)
                    Thread.sleep(50)
                }
                if (focusedDisplay() != displayId) throw IllegalStateException("focus_unavailable")
                val before = providerCall(uri, "input", null, request)
                if (before == null || before.containsKey("error") || before.getLong("session", -1) <= previousSession) {
                    renewInputFocus(target, focusedPackage)
                }
            }
            val deadline = android.os.SystemClock.uptimeMillis() + 3000
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                request.putString("operation", "session")
                request.remove("session")
                val session = providerCall(uri, "input", null, request)
                if (session != null && !session.containsKey("error") && session.getLong("session") > previousSession) {
                    request.putLong("session", session.getLong("session"))
                    request.putString("operation", operation)
                    request.putString("inputOwner", args.getString("inputOwner"))
                    request.putString("inputLease", args.getString("inputLease"))
                    if (args.has("value")) request.putString("value", args.getString("value"))
                    val result = providerCall(uri, "input", null, request)
                    if (result != null && !result.containsKey("error")) return
                    if (result == null || result.getString("error") != "stale_input") throw IllegalStateException(if (result == null) "action_failed" else result.getString("error"))
                }
                Thread.sleep(50)
            }
            throw HiddenCommandFailure("not_found", "Tap an editable input field before entering text")
        } finally {
            Thread.interrupted()
            try {
                if (!deviceInput) restoreInput(uri, previous, enabled)
            } finally {
                restoreFocus(recovery)
            }
            providerCall(uri, "clear", null, Bundle())
        }
    }

    private fun renewInputFocus(target: HiddenTarget, packageName: String) {
        val wrapperClass = Class.forName("android.window.WindowInfosListenerForTest")
        val listenerClass = Class.forName("android.window.WindowInfosListener")
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
        val wrapper = wrapperClass.getConstructor().newInstance()
        val consumer = java.util.function.Consumer<Any> { }
        wrapperClass.getMethod("addWindowInfosListener", java.util.function.Consumer::class.java).invoke(wrapper, consumer)
        try {
            val listenersField = wrapperClass.getDeclaredField("mListeners")
            listenersField.isAccessible = true
            val listener = (listenersField.get(wrapper) as Map<*, *>).values.iterator().next()
            val deadline = android.os.SystemClock.uptimeMillis() + 2000
            var selected: Any? = null
            while (selected == null && android.os.SystemClock.uptimeMillis() < deadline) {
                displays.guard(target)
                val state = listenerClass.getMethod("register").invoke(listener) as android.util.Pair<*, *>
                selected = inputWindow(state.first as Array<*>, target.displayId, packageName, uid)
                if (selected == null) Thread.sleep(50)
            }
            if (selected == null) throw IllegalStateException("focus_unavailable")
            val token = windowClass.getField("token").get(selected) as IBinder
            val name = windowClass.getField("name").get(selected) as String
            val transactionClass = Class.forName($$"android.view.SurfaceControl$Transaction")
            displays.guard(target)
            (transactionClass.getConstructor().newInstance() as AutoCloseable).use { transaction ->
                transactionClass.getMethod("removeCurrentInputFocus", Int::class.javaPrimitiveType).invoke(transaction, target.displayId)
                transactionClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(transaction, true)
            }
            displays.guard(target)
            val state = listenerClass.getMethod("register").invoke(listener) as android.util.Pair<*, *>
            val current = inputWindow(state.first as Array<*>, target.displayId, packageName, uid)
            if (current == null || token != windowClass.getField("token").get(current)) throw IllegalStateException("focus_unavailable")
            (transactionClass.getConstructor().newInstance() as AutoCloseable).use { transaction ->
                transactionClass.getMethod("setFocusedWindow", IBinder::class.java, String::class.java, Int::class.javaPrimitiveType).invoke(transaction, token, name, target.displayId)
                transactionClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(transaction, true)
            }
        } finally {
            wrapperClass.getMethod("removeWindowInfosListener", java.util.function.Consumer::class.java).invoke(wrapper, consumer)
        }
    }

    private fun inputWindow(windows: Array<*>, displayId: Int, packageName: String, uid: Int): Any? {
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val configClass = Class.forName("android.os.InputConfig")
        val excluded = configClass.getField("NOT_VISIBLE").getInt(null) or configClass.getField("NOT_FOCUSABLE").getInt(null)
        for (window in windows) {
            val type = windowClass.getField("layoutParamsType").getInt(window)
            if (windowClass.getField("displayId").getInt(window) == displayId &&
                windowClass.getField("inputConfig").getInt(window) and excluded == 0 &&
                (type >= android.view.WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW && type <= android.view.WindowManager.LayoutParams.LAST_APPLICATION_WINDOW ||
                    type >= android.view.WindowManager.LayoutParams.FIRST_SUB_WINDOW && type <= android.view.WindowManager.LayoutParams.LAST_SUB_WINDOW) &&
                windowClass.getField("token").get(window) != null) {
                if (windowClass.getField("ownerUid").getInt(window) != uid || packageName != windowClass.getField("packageName").get(window)) return null
                return window
            }
        }
        return null
    }

    fun focusedRoot(): Any? =
        Class.forName("android.app.IActivityTaskManager").getMethod("getFocusedRootTaskInfo").invoke(tasks.service)

    private fun focusedDisplay(): Int {
        val focused = focusedRoot() ?: return -1
        return focused.javaClass.getField("displayId").getInt(focused)
    }

    fun restoreFocus(saved: Bundle) {
        val previous = saved.getInt("focusTask", -1)
        val controlledDisplay = saved.getInt("controlledDisplay", -1)
        if (previous < 0 || focusedDisplay() != controlledDisplay) return
        for (task in tasks.tasks()) {
            if (tasks.displayId(task) == controlledDisplay) {
                if (task.taskId == saved.getInt("controlledTask", -1)) Class.forName("android.app.IActivityTaskManager").getMethod("setFocusedRootTask", Int::class.javaPrimitiveType).invoke(tasks.service, previous)
                return
            }
        }
    }

    fun recoverInput() {
        val uri = inputProvider
        val saved = providerCall(uri, "recovery", null, Bundle()) ?: return
        if (saved.getString("previous", "")!!.isNotEmpty()) {
            if (inputMethod == HiddenShell.command("settings", "get", "secure", "default_input_method").trim()) {
                restoreInput(uri, saved.getString("previous")!!, saved.getString("enabled", "")!!)
            } else {
                if (!saved.getString("enabled", "")!!.split(":").contains(inputMethod)) HiddenShell.command("ime", "disable", inputMethod)
            }
        }
        restoreFocus(saved)
        providerCall(uri, "clear", null, Bundle())
    }

    private fun restoreInput(uri: Uri, previous: String, enabled: String) {
        if (previous.isNotEmpty() && previous != "null" && inputMethod == HiddenShell.command("settings", "get", "secure", "default_input_method").trim()) HiddenShell.command("ime", "set", previous)
        if (!enabled.split(":").contains(inputMethod)) HiddenShell.command("ime", "disable", inputMethod)
    }

    private fun cancelGesture(displayId: Int, x: Float, y: Float) {
        val now = android.os.SystemClock.uptimeMillis()
        val event = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_CANCEL, x, y, 0)
        try {
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            android.view.InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
            val type = Class.forName("android.hardware.input.InputManagerGlobal")
            type.getMethod("injectInputEvent", android.view.InputEvent::class.java, Int::class.javaPrimitiveType).invoke(type.getMethod("getInstance").invoke(null), event, 2)
        } catch (ignored: Exception) {
        } finally {
            event.recycle()
        }
    }

}
