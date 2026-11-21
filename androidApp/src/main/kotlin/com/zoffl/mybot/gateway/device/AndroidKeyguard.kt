package com.zoffl.mybot.gateway.device

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.telephony.TelephonyManager
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.util.Result
import java.io.Closeable
import java.nio.CharBuffer

class AndroidKeyguard(private val context: Context, private val time: UnlockDeadline) : Closeable {
    private val windowType by lazy { Class.forName("android.view.IWindowManager") }
    private val trustType by lazy { Class.forName("android.app.trust.ITrustManager") }
    private val window by lazy { systemService("window", windowType) }
    private val trust by lazy { systemService("trust", trustType) }
    private val userId by lazy { Context::class.java.getMethod("getUserId").invoke(context) as Int }
    private val users by lazy { context.getSystemService(UserManager::class.java) }
    private val display by lazy { context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) }
    private var automation: UiAutomation? = null

    fun currentUser(): Boolean = users.isUserForeground
    fun awake(): Boolean = display?.state == Display.STATE_ON
    fun secure(): Boolean = trustStatus("isDeviceSecure")
    fun unlocked(): Boolean = currentUser() && awake() && !trustStatus("isDeviceLocked") && !keyguardLocked()

    private fun systemService(name: String, type: Class<*>): Any {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getServiceOrThrow", String::class.java).invoke(null, name)
        return Class.forName(type.name + "\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder) as Any
    }

    private fun keyguardLocked(): Boolean = windowType.getMethod("isKeyguardLocked").invoke(window) as Boolean

    private fun trustStatus(method: String): Boolean =
        trustType.getMethod(method, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(trust, userId, Context.DEVICE_ID_DEFAULT) as Boolean

    fun wake(): Boolean {
        if (!currentUser() || !time.active()) return false
        PowerManager::class.java.getMethod("wakeUp", Long::class.javaPrimitiveType)
            .invoke(context.getSystemService(PowerManager::class.java), SystemClock.uptimeMillis())
        return true
    }

    fun dismiss(): Boolean {
        if (!currentUser() || !time.active()) return false
        val response = HiddenShell.command("wm", "dismiss-keyguard")
        return response is Result.Success && response.value.isBlank()
    }

    fun connect(): Boolean {
        val physical = display ?: return false
        val connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
        val client = UiAutomation::class.java.getConstructor(Context::class.java, Class.forName("android.app.IUiAutomationConnection"))
            .newInstance(context.createDisplayContext(physical), connection)
        automation = client
        UiAutomation::class.java.getMethod("connectWithTimeout", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            .invoke(client, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES, 3_000L)
        client.serviceInfo = client.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        return true
    }

    override fun close() {
        val client = automation ?: return
        automation = null
        UiAutomation::class.java.getMethod("destroy").invoke(client)
    }

    fun hasControls(kind: CredentialKind): Boolean = when (kind) {
        CredentialKind.Pin -> pinPad() != null
        CredentialKind.Password -> password() != null
        CredentialKind.None -> false
    }

    fun hasPinSubmit(): Boolean = pinSubmit() != null

    fun pressDigit(digit: Char): Boolean {
        val pad = pinPad() ?: return false
        val key = if (pad.viewIdResourceName == "com.android.systemui:id/keyguard_pin_view") {
            pad.control("key$digit")
        } else {
            val label = pad.find { it.text?.toString() == digit.toString() } ?: return false
            generateSequence(label) { it.parent }.takeWhile { it != pad }.firstOrNull { it.isClickable }
        }
        return key?.click() == true
    }

    fun focusPassword(): Boolean {
        val field = password() ?: return false
        return time.active() && (field.isFocused || field.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
    }

    fun passwordFocused(): Boolean = password()?.isFocused == true

    fun setPassword(secret: CharArray): Boolean {
        val field = password()?.takeIf { it.isFocused } ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, CharBuffer.wrap(secret))
        }
        return try {
            time.active() && field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            args.clear()
        }
    }

    fun submit(kind: CredentialKind): Boolean = when (kind) {
        CredentialKind.Pin -> pinSubmit()?.click() == true
        CredentialKind.Password -> password()?.takeIf { it.isFocused && time.active() }
            ?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
        CredentialKind.None -> false
    }

    private fun root(): AccessibilityNodeInfo? {
        if (!currentUser() || !awake() || !keyguardLocked() || !trustStatus("isDeviceLocked")) return null
        val window = automation?.windows?.singleOrNull {
            it.displayId == Display.DEFAULT_DISPLAY && it.type == AccessibilityWindowInfo.TYPE_SYSTEM && it.isFocused
        } ?: return null
        return window.root?.takeIf { it.packageName == "com.android.systemui" }
    }

    private fun pinPad(): AccessibilityNodeInfo? {
        val pad = root()?.control("keyguard_pin_view", "pin_pad_grid") ?: return null
        if (pad.viewIdResourceName == "com.android.systemui:id/pin_pad_grid") {
            val phone = context.getSystemService(TelephonyManager::class.java)
            if ((0 until phone.activeModemCount).any { slot ->
                    val state = phone.getSimState(slot)
                    state == TelephonyManager.SIM_STATE_PIN_REQUIRED || state == TelephonyManager.SIM_STATE_PUK_REQUIRED
                }) return null
        }
        return pad
    }

    private fun pinSubmit(): AccessibilityNodeInfo? = pinPad()?.control("key_enter")

    private fun password(): AccessibilityNodeInfo? = root()?.control("passwordEntry", "bouncer_text_entry")
        ?.takeIf { it.isEditable && it.isPassword }

    private fun AccessibilityNodeInfo.click(): Boolean =
        isEnabled && isVisibleToUser && isClickable && time.active() && performAction(AccessibilityNodeInfo.ACTION_CLICK)

    private fun AccessibilityNodeInfo.control(vararg names: String): AccessibilityNodeInfo? = find { node ->
        node.isEnabled && node.isVisibleToUser && names.any { node.viewIdResourceName == "com.android.systemui:id/$it" }
    }

    private fun AccessibilityNodeInfo.find(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (packageName != "com.android.systemui") return null
        if (matches(this)) return this
        for (index in 0 until childCount) {
            getChild(index)?.find(matches)?.let { return it }
        }
        return null
    }
}
