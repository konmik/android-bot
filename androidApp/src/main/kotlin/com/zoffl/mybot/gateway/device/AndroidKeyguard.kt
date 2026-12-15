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
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.handleFailure
import java.io.Closeable
import java.nio.CharBuffer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class AndroidKeyguard(
    private val context: Context,
    private val shell: HiddenShell,
    private val ioDispatcher: CoroutineDispatcher,
) : Closeable {
    private var automation: UiAutomation? = null

    private fun windowType() = Class.forName("android.view.IWindowManager")
    private fun trustType() = Class.forName("android.app.trust.ITrustManager")
    private fun userId() = Context::class.java.getMethod("getUserId").invoke(context) as Int
    private fun display() = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

    private fun systemService(name: String, type: Class<*>): Any {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getServiceOrThrow", String::class.java).invoke(null, name)
        return Class.forName(type.name + "\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder) as Any
    }

    private fun keyguardLocked(): Boolean = windowType().getMethod("isKeyguardLocked").invoke(systemService("window", windowType())) as Boolean

    private fun trustStatus(method: String): Boolean =
        trustType().getMethod(method, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(systemService("trust", trustType()), userId(), Context.DEVICE_ID_DEFAULT) as Boolean

    suspend fun isUserForeground(): Boolean = withContext(ioDispatcher) { context.getSystemService(UserManager::class.java).isUserForeground }
    suspend fun isAwake(): Boolean = withContext(ioDispatcher) { display()?.state == Display.STATE_ON }
    suspend fun isDeviceSecure(): Boolean = withContext(ioDispatcher) { trustStatus("isDeviceSecure") }
    suspend fun isUnlocked(): Boolean = withContext(ioDispatcher) {
        context.getSystemService(UserManager::class.java).isUserForeground &&
            display()?.state == Display.STATE_ON && !trustStatus("isDeviceLocked") && !keyguardLocked()
    }

    suspend fun wake(): Boolean = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        if (!context.getSystemService(UserManager::class.java).isUserForeground) return@withContext false
        PowerManager::class.java.getMethod("wakeUp", Long::class.javaPrimitiveType)
            .invoke(context.getSystemService(PowerManager::class.java), SystemClock.uptimeMillis())
        true
    }

    suspend fun dismiss(): Boolean {
        currentCoroutineContext().ensureActive()
        if (!isUserForeground()) return false
        val response = shell.command("wm", "dismiss-keyguard")
        return response is Result.Success && response.value.isBlank()
    }

    suspend fun connect(): Boolean = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        val physical = display() ?: return@withContext false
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
        true
    }

    override fun close() {
        val client = automation ?: return
        automation = null
        captureResult({}) { UiAutomation::class.java.getMethod("destroy").invoke(client) }.handleFailure { }
    }

    suspend fun hasControls(kind: CredentialKind): Boolean = withContext(ioDispatcher) {
        when (kind) {
            CredentialKind.Pin -> pinPad() != null
            CredentialKind.Password -> password() != null
            CredentialKind.None -> false
        }
    }

    suspend fun hasPinSubmit(): Boolean = withContext(ioDispatcher) { pinSubmit() != null }

    suspend fun pressDigit(digit: Char): Boolean = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        val pad = pinPad() ?: return@withContext false
        val key = if (pad.viewIdResourceName == "com.android.systemui:id/keyguard_pin_view") {
            pad.control("key$digit")
        } else {
            val label = pad.find { it.text?.toString() == digit.toString() } ?: return@withContext false
            generateSequence(label) { it.parent }.takeWhile { it != pad }.firstOrNull { it.isClickable }
        }
        key?.click() == true
    }

    suspend fun focusPassword(): Boolean = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        val field = password() ?: return@withContext false
        field.isFocused || field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    suspend fun passwordFocused(): Boolean = withContext(ioDispatcher) { password()?.isFocused == true }

    suspend fun setPassword(secret: CharArray): Boolean = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        val field = password()?.takeIf { it.isFocused } ?: return@withContext false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, CharBuffer.wrap(secret)) }
        try { field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) } finally { args.clear() }
    }

    suspend fun submit(kind: CredentialKind): Boolean = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        when (kind) {
            CredentialKind.Pin -> pinSubmit()?.click() == true
            CredentialKind.Password -> password()?.takeIf { it.isFocused }
                ?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
            CredentialKind.None -> false
        }
    }

    private fun root(): AccessibilityNodeInfo? {
        if (!context.getSystemService(UserManager::class.java).isUserForeground ||
            display()?.state != Display.STATE_ON || !keyguardLocked() || !trustStatus("isDeviceLocked")) return null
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
        isEnabled && isVisibleToUser && isClickable && performAction(AccessibilityNodeInfo.ACTION_CLICK)

    private fun AccessibilityNodeInfo.control(vararg names: String): AccessibilityNodeInfo? = find { node ->
        node.isEnabled && node.isVisibleToUser && names.any { node.viewIdResourceName == "com.android.systemui:id/$it" }
    }

    private fun AccessibilityNodeInfo.find(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (packageName != "com.android.systemui") return null
        if (matches(this)) return this
        for (index in 0 until childCount) getChild(index)?.find(matches)?.let { return it }
        return null
    }
}
