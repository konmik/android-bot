package com.zoffl.mybot.device

import android.accessibilityservice.AccessibilityServiceInfo
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import android.app.UiAutomation
import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Arrays
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import android.os.Process

@SuppressLint("PrivateApi")
class ScreenUnlock(private val context: Context, private val cancelled: AtomicBoolean) {
    private val deadline = SystemClock.uptimeMillis() + 8000
    private var trust: Any? = null
    private var window: Any? = null
    private lateinit var automation: UiAutomation
    private val pressed = HashMap<Int, KeyEvent>()
    private var stage = "initialization"

    fun stage(): String = stage

    fun unlock(kind: String, secret: CharArray): Result<Unit, DeviceError> {
        var events: Array<KeyEvent>? = null
        var connected = false
        var connection: Any? = null
        fun perform(): Result<Unit, DeviceError> {
            trust = service("trust", "android.app.trust.ITrustManager")
            window = service("window", "android.view.IWindowManager")
            stage = "validation"
            checkActive().handleFailure { return Result.Failure(it) }
            if (unlocked()) return Result.Success(Unit)
            if (kind == "None") {
                if (secret.isNotEmpty()) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
            } else {
                if ((kind != "Pin" && kind != "Password") || secret.size < 4 || secret.size > 64) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
                if (kind == "Pin") for (value in secret) if (value !in '0'..'9') return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
                for (value in secret) if (Character.isISOControl(value)) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
                events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(secret)
                if (events == null) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
            }
            val activities = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
            val currentUser = Class.forName("android.app.IActivityManager").getMethod("getCurrentUser").invoke(activities)
            val user = currentUser.javaClass.getField("id").getInt(currentUser)
            if (user != Process.myUid() / 100000) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
            stage = "automation_connection"
            connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
            automation = UiAutomation::class.java.getConstructor(Looper::class.java,
                Class.forName("android.app.IUiAutomationConnection")).newInstance(Looper.getMainLooper(), connection)
            UiAutomation::class.java.getMethod("connectWithTimeout", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
                .invoke(automation, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES, 1500L)
            connected = true
            val info = automation.serviceInfo
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            automation.serviceInfo = info
            stage = "wake"
            if (!interactive()) key(KeyEvent.KEYCODE_WAKEUP).handleFailure { return Result.Failure(it) }
            var awakeSince = 0L
            while (true) {
                checkActive().handleFailure { return Result.Failure(it) }
                val display = context.getSystemService(DisplayManager::class.java).getDisplay(0)
                if (interactive() && display != null && display.state == Display.STATE_ON) {
                    if (awakeSince == 0L) awakeSince = SystemClock.uptimeMillis()
                    if (SystemClock.uptimeMillis() - awakeSince >= 350) break
                } else awakeSince = 0
                Thread.sleep(40)
            }
            if (unlocked()) return Result.Success(Unit)
            stage = "credential_surface"
            val dismiss = ProcessBuilder("wm", "dismiss-keyguard").redirectErrorStream(true).start()
            try {
                dismiss.waitFor(500, TimeUnit.MILLISECONDS)
            } finally {
                dismiss.destroy()
            }
            if (kind == "None") {
                if (deviceLocked()) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
                if (!unlocked()) swipe().handleFailure { return Result.Failure(it) }
                while (!unlocked()) {
                    checkActive().handleFailure { return Result.Failure(it) }
                    if (deviceLocked()) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
                    Thread.sleep(50)
                }
                return Result.Success(Unit)
            }
            var field = field(kind).getOrElse { return Result.Failure(it) }
            if (field == null) {
                swipe().handleFailure { return Result.Failure(it) }
                field = field(kind).getOrElse { return Result.Failure(it) }
                while (field == null) {
                    checkActive().handleFailure { return Result.Failure(it) }
                    if (unlocked()) return Result.Success(Unit)
                    Thread.sleep(60)
                    field = field(kind).getOrElse { return Result.Failure(it) }
                }
            }
            checkActive().handleFailure { return Result.Failure(it) }
            stage = "clear_field"
            var currentField: AccessibilityNodeInfo = field
            var deleted = 0
            while (currentField.text != null && currentField.text.isNotEmpty() && !currentField.isShowingHintText) {
                if (deleted++ >= 64) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
                key(KeyEvent.KEYCODE_DEL).handleFailure { return Result.Failure(it) }
                currentField = field(kind).getOrElse { return Result.Failure(it) } ?: return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
            }
            field = field(kind).getOrElse { return Result.Failure(it) } ?: return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
            stage = "credential_input"
            for (event in events ?: return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))) {
                checkActive().handleFailure { return Result.Failure(it) }
                if (unlocked()) return Result.Success(Unit)
                if (event.action == KeyEvent.ACTION_DOWN && field != field(kind).getOrElse { return Result.Failure(it) }) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
                inject(KeyEvent.changeTimeRepeat(event, SystemClock.uptimeMillis(), 0)).handleFailure { return Result.Failure(it) }
            }
            stage = "confirmation"
            while (true) {
                checkActive().handleFailure { return Result.Failure(it) }
                if (unlocked()) return Result.Success(Unit)
                val ready = field(kind).getOrElse { return Result.Failure(it) }
                if (ready != null) {
                    val text = ready.text
                    if (field != ready || text == null || ready.isShowingHintText || text.length != secret.size) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
                    if (canConfirm(kind, ready)) {
                        checkActive().handleFailure { return Result.Failure(it) }
                        if (unlocked()) return Result.Success(Unit)
                        key(KeyEvent.KEYCODE_ENTER).handleFailure { return Result.Failure(it) }
                        break
                    }
                }
                Thread.sleep(35)
            }
            while (!unlocked()) {
                checkActive().handleFailure { return Result.Failure(it) }
                Thread.sleep(50)
            }
            return Result.Success(Unit)
        }
        var cleanupFailure: DeviceError? = null
        val result = try { perform() }
        catch (error: Exception) { Result.Failure(DeviceError("screen_unlock_failed", error.message ?: "Screen unlock was not confirmed.")) }
        finally {
            Arrays.fill(secret, '\u0000')
            events?.let { Arrays.fill(it, null) }
            for (event in pressed.values) {
                try {
                    when (send(KeyEvent.changeAction(event, KeyEvent.ACTION_UP))) {
                        is Result.Success -> Unit
                        is Result.Failure -> cleanupFailure = DeviceError("screen_unlock_failed", "Screen unlock cleanup failed.")
                    }
                } catch (error: Exception) {
                    cleanupFailure = DeviceError("screen_unlock_failed", error.message ?: "Screen unlock cleanup failed.")
                }
            }
            pressed.clear()
            if (connected) {
                try { UiAutomation::class.java.getMethod("disconnect").invoke(automation) }
                catch (error: Exception) { cleanupFailure = DeviceError("screen_unlock_failed", error.message ?: "Screen unlock cleanup failed.") }
            }
            else connection?.let { previous ->
                try { previous.javaClass.getMethod("disconnect").invoke(previous) } catch (_: Exception) { }
            }
        }
        return if (result is Result.Failure) result else cleanupFailure?.let { Result.Failure(it) } ?: result
    }

    private fun service(name: String, type: String): Any? {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name) as IBinder?
        return Class.forName($$"$${type}$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }

    private fun interactive(): Boolean = context.getSystemService(DisplayManager::class.java).getDisplay(0).state == Display.STATE_ON

    private fun deviceLocked(): Boolean = Class.forName("android.app.trust.ITrustManager")
        .getMethod("isDeviceLocked", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        .invoke(trust, Process.myUid() / 100000, 0) as Boolean

    private fun keyguardLocked(): Boolean = Class.forName("android.view.IWindowManager").getMethod("isKeyguardLocked").invoke(window) as Boolean

    private fun unlocked(): Boolean = interactive() && !deviceLocked() && !keyguardLocked()

    private fun checkActive(): Result<Unit, DeviceError> {
        if (cancelled.get() || Thread.currentThread().isInterrupted || SystemClock.uptimeMillis() >= deadline) {
            return Result.Failure(DeviceError("screen_unlock_failed", "screen_unlock_failed"))
        }
        return Result.Success(Unit)
    }

    private fun field(kind: String): Result<AccessibilityNodeInfo?, DeviceError> {
        checkActive().handleFailure { return Result.Failure(it) }
        if (!deviceLocked() || !keyguardLocked()) return Result.Success(null)
        for (window in automation.windows) {
            if (window.displayId != 0 || !window.isFocused) continue
            val root = window.root
            if (root == null || !"com.android.systemui".contentEquals(root.packageName ?: "")) continue
            val id = "com.android.systemui:id/" + if (kind == "Pin") "pinEntry" else "passwordEntry"
            for (node in root.findAccessibilityNodeInfosByViewId(id)) {
                if (!node.isFocused || !node.isPassword || !node.isVisibleToUser || !node.isEnabled) continue
                var credential = false
                var bouncer = false
                var parent = node.parent
                while (parent != null) {
                    val parentId = parent.viewIdResourceName
                    if (("com.android.systemui:id/" + if (kind == "Pin") "keyguard_pin_view" else "keyguard_password_view") == parentId) credential = true
                    if (parentId == "com.android.systemui:id/keyguard_bouncer_container") bouncer = true
                    parent = parent.parent
                }
                if (credential && bouncer) return Result.Success(node)
            }
        }
        return Result.Success(null)
    }

    private fun key(code: Int): Result<Unit, DeviceError> {
        val now = SystemClock.uptimeMillis()
        inject(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0)).handleFailure { return Result.Failure(it) }
        return inject(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }

    private fun canConfirm(kind: String, field: AccessibilityNodeInfo): Boolean {
        if (kind == "Password") return true
        var parent = field.parent
        while (parent != null) {
            if (parent.viewIdResourceName == "com.android.systemui:id/keyguard_pin_view") {
                for (enter in parent.findAccessibilityNodeInfosByViewId("com.android.systemui:id/key_enter")) {
                    if (enter.isVisibleToUser && enter.isEnabled) return true
                }
                return false
            }
            parent = parent.parent
        }
        return false
    }

    private fun swipe(): Result<Unit, DeviceError> {
        val metrics = DisplayMetrics()
        context.getSystemService(DisplayManager::class.java).getDisplay(0).getRealMetrics(metrics)
        val start = SystemClock.uptimeMillis()
        for (step in 0..12) {
            checkActive().handleFailure { return Result.Failure(it) }
            val action = when (step) {
                0 -> MotionEvent.ACTION_DOWN
                12 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                metrics.widthPixels / 2f, metrics.heightPixels * (0.85f - 0.65f * step / 12), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                inject(event).handleFailure { return Result.Failure(it) }
            } finally {
                event.recycle()
            }
            Thread.sleep(20)
        }
        return Result.Success(Unit)
    }

    private fun inject(event: InputEvent): Result<Unit, DeviceError> {
        checkActive().handleFailure { return Result.Failure(it) }
        send(event).handleFailure { return Result.Failure(it) }
        if (event is KeyEvent) {
            if (event.action == KeyEvent.ACTION_DOWN) pressed[event.keyCode] = event
            else pressed.remove(event.keyCode)
        }
        return Result.Success(Unit)
    }

    private fun send(event: InputEvent): Result<Unit, DeviceError> {
        InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, 0)
        val manager = Class.forName("android.hardware.input.InputManagerGlobal")
        val accepted = manager.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            .invoke(manager.getMethod("getInstance").invoke(null), event, 2) as Boolean
        return if (accepted) Result.Success(Unit) else Result.Failure(DeviceError("screen_unlock_failed", "screen_unlock_failed"))
    }
}
