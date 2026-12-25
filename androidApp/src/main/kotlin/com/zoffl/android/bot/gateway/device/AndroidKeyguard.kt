package com.zoffl.android.bot.gateway.device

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
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import java.io.Closeable
import java.nio.CharBuffer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val SIM_LOCKED_STATES = setOf(
    TelephonyManager.SIM_STATE_PIN_REQUIRED,
    TelephonyManager.SIM_STATE_PUK_REQUIRED,
)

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
    suspend fun isUnlocked(): Boolean = withContext(ioDispatcher) { isUnlockedBlocking() }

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

    suspend fun hasControls(kind: CredentialKind): Boolean = withContext(ioDispatcher) { hasControlsBlocking(kind) }

    suspend fun hasPinSubmit(): Boolean = withContext(ioDispatcher) { pinSubmit() != null }

    suspend fun pressDigit(digit: Char): Boolean = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        pressDigitBlocking(digit)
    }

    suspend fun focusPassword(): Boolean = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        focusPasswordBlocking()
    }

    suspend fun passwordFocused(): Boolean = withContext(ioDispatcher) { isPasswordFocusedBlocking() }

    suspend fun setPassword(secret: CharArray): Boolean = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        setPasswordBlocking(secret)
    }

    suspend fun submit(kind: CredentialKind): Boolean = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        submitBlocking(kind)
    }

    private fun isUnlockedBlocking(): Boolean =
        isForegroundAwake() && !trustStatus("isDeviceLocked") && !keyguardLocked()

    private fun isForegroundAwake(): Boolean =
        context.getSystemService(UserManager::class.java).isUserForeground && display()?.state == Display.STATE_ON

    private fun hasControlsBlocking(kind: CredentialKind): Boolean = when (kind) {
        CredentialKind.Pin -> hasPinPad()
        CredentialKind.Password -> hasPasswordField()
        CredentialKind.None -> false
    }

    private fun hasPinPad(): Boolean = pinPad() != null

    private fun hasPasswordField(): Boolean = password() != null

    private fun focusPasswordBlocking(): Boolean {
        val field = password() ?: return false
        return focusPasswordField(field)
    }

    private fun focusPasswordField(field: AccessibilityNodeInfo): Boolean {
        if (field.isFocused) return true
        return field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    private fun isPasswordFocusedBlocking(): Boolean {
        val field = password() ?: return false
        return field.isFocused
    }

    private fun setPasswordBlocking(secret: CharArray): Boolean {
        val field = password() ?: return false
        return setFocusedPassword(field, secret)
    }

    private fun setFocusedPassword(field: AccessibilityNodeInfo, secret: CharArray): Boolean {
        if (!field.isFocused) return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, CharBuffer.wrap(secret)) }
        return try { field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) } finally { args.clear() }
    }

    private fun pressDigitBlocking(digit: Char): Boolean {
        val pad = pinPad() ?: return false
        return clickDigitKey(pad, digit)
    }

    private fun clickDigitKey(pad: AccessibilityNodeInfo, digit: Char): Boolean {
        val key = findDigitKey(pad, digit) ?: return false
        return key.click()
    }

    private fun findDigitKey(pad: AccessibilityNodeInfo, digit: Char): AccessibilityNodeInfo? {
        if (pad.viewIdResourceName == "com.android.systemui:id/keyguard_pin_view") {
            return pad.control("key$digit")
        }
        return findLabeledDigitKey(pad, digit)
    }

    private fun findLabeledDigitKey(pad: AccessibilityNodeInfo, digit: Char): AccessibilityNodeInfo? {
        val label = pad.find { matchesDigitLabel(it, digit) } ?: return null
        return findClickableAncestor(label, pad)
    }

    private fun matchesDigitLabel(node: AccessibilityNodeInfo, digit: Char): Boolean =
        node.text?.toString() == digit.toString()

    private fun findClickableAncestor(node: AccessibilityNodeInfo?, stopAt: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node == null) return null
        return checkClickableAncestor(node, stopAt)
    }

    private fun checkClickableAncestor(node: AccessibilityNodeInfo, stopAt: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node == stopAt) return null
        return clickableOrParent(node, stopAt)
    }

    private fun clickableOrParent(node: AccessibilityNodeInfo, stopAt: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isClickable) return node
        return findClickableAncestor(node.parent, stopAt)
    }

    private fun submitBlocking(kind: CredentialKind): Boolean =
        if (kind == CredentialKind.Pin) clickPinSubmit() else submitPasswordIfNeeded(kind)

    private fun submitPasswordIfNeeded(kind: CredentialKind): Boolean =
        if (kind == CredentialKind.Password) submitPassword() else false

    private fun clickPinSubmit(): Boolean {
        val button = pinSubmit() ?: return false
        return button.click()
    }

    private fun submitPassword(): Boolean {
        val field = password() ?: return false
        return submitFocusedPassword(field)
    }

    private fun submitFocusedPassword(field: AccessibilityNodeInfo): Boolean {
        if (!field.isFocused) return false
        return field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    private fun findKeyguardNode(select: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (!isKeyguardActive()) return null
        val windows = automation?.windows ?: return null
        return findInFocusedOrSystemWindows(windows, select)
    }

    private fun isKeyguardActive(): Boolean =
        isForegroundAwake() && keyguardLocked() && trustStatus("isDeviceLocked")

    private fun findInFocusedOrSystemWindows(
        windows: List<AccessibilityWindowInfo>,
        select: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo? {
        val focused = findFocusedSystemWindow(windows)
        if (focused != null) return selectFromSystemWindow(focused, select)
        return findUniqueInSystemWindows(windows, select)
    }

    private fun findFocusedSystemWindow(windows: List<AccessibilityWindowInfo>): AccessibilityWindowInfo? {
        var match: AccessibilityWindowInfo? = null
        for (window in windows) {
            if (!isFocusedSystemWindow(window)) continue
            if (match != null) return null
            match = window
        }
        return match
    }

    private fun findUniqueInSystemWindows(
        windows: List<AccessibilityWindowInfo>,
        select: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo? {
        var match: AccessibilityNodeInfo? = null
        for (window in windows) {
            val found = selectIfDefaultSystemWindow(window, select) ?: continue
            if (match != null) return null
            match = found
        }
        return match
    }

    private fun selectIfDefaultSystemWindow(
        window: AccessibilityWindowInfo,
        select: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo? {
        if (!isDefaultSystemWindow(window)) return null
        return selectFromSystemWindow(window, select)
    }

    private fun selectFromSystemWindow(
        window: AccessibilityWindowInfo,
        select: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo? {
        val rootNode = systemUiRoot(window) ?: return null
        return select(rootNode)
    }

    private fun isFocusedSystemWindow(window: AccessibilityWindowInfo): Boolean {
        if (!isDefaultSystemWindow(window)) return false
        return window.isFocused
    }

    private fun isDefaultSystemWindow(window: AccessibilityWindowInfo): Boolean {
        if (window.displayId != Display.DEFAULT_DISPLAY) return false
        return window.type == AccessibilityWindowInfo.TYPE_SYSTEM
    }

    private fun systemUiRoot(window: AccessibilityWindowInfo): AccessibilityNodeInfo? {
        val node = window.root ?: return null
        return systemUiNode(node)
    }

    private fun systemUiNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        if (node.packageName == "com.android.systemui") node else null

    private fun pinPad(): AccessibilityNodeInfo? = findKeyguardNode(::findUnlockedPinPad)

    private fun findUnlockedPinPad(rootNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val pad = rootNode.control("keyguard_pin_view", "pin_pad_grid") ?: return null
        return rejectSimLockedPad(pad)
    }

    private fun rejectSimLockedPad(pad: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (pad.viewIdResourceName != "com.android.systemui:id/pin_pad_grid") return pad
        return padIfSimUnlocked(pad)
    }

    private fun padIfSimUnlocked(pad: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        if (isSimLocked()) null else pad

    private fun isSimLocked(): Boolean {
        val phone = context.getSystemService(TelephonyManager::class.java)
        var locked = false
        for (slot in 0 until phone.activeModemCount) {
            locked = locked or isSimLockedState(phone.getSimState(slot))
        }
        return locked
    }

    private fun isSimLockedState(state: Int): Boolean = state in SIM_LOCKED_STATES

    private fun pinSubmit(): AccessibilityNodeInfo? = pinPad()?.control("key_enter")

    private fun password(): AccessibilityNodeInfo? = findKeyguardNode(::findPasswordField)

    private fun findPasswordField(rootNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val field = rootNode.control("passwordEntry", "bouncer_text_entry") ?: return null
        return editablePasswordField(field)
    }

    private fun editablePasswordField(field: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (!field.isEditable) return null
        return verifiedPasswordField(field)
    }

    private fun verifiedPasswordField(field: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        if (field.isPassword) field else null

    private fun AccessibilityNodeInfo.click(): Boolean {
        if (!isEnabled) return false
        return clickEnabled()
    }

    private fun AccessibilityNodeInfo.clickEnabled(): Boolean {
        if (!isVisibleToUser) return false
        return clickVisible()
    }

    private fun AccessibilityNodeInfo.clickVisible(): Boolean {
        if (!isClickable) return false
        return performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun AccessibilityNodeInfo.control(vararg names: String): AccessibilityNodeInfo? {
        val ids = names.mapTo(HashSet(names.size)) { "com.android.systemui:id/$it" }
        return find { node -> matchesControl(node, ids) }
    }

    private fun matchesControl(node: AccessibilityNodeInfo, ids: Set<String>): Boolean {
        if (!node.isEnabled) return false
        return matchesVisibleControl(node, ids)
    }

    private fun matchesVisibleControl(node: AccessibilityNodeInfo, ids: Set<String>): Boolean {
        if (!node.isVisibleToUser) return false
        return node.viewIdResourceName in ids
    }

    private fun AccessibilityNodeInfo.find(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (packageName != "com.android.systemui") return null
        return findInSystemUiNode(matches)
    }

    private fun AccessibilityNodeInfo.findInSystemUiNode(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (matches(this)) return this
        return findInChildren(0, matches)
    }

    private fun AccessibilityNodeInfo.findInChildren(index: Int, matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (index >= childCount) return null
        return findInChildOrNext(index, matches)
    }

    private fun AccessibilityNodeInfo.findInChildOrNext(index: Int, matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        findInOptionalChild(getChild(index), matches) ?: findInChildren(index + 1, matches)

    private fun findInOptionalChild(
        child: AccessibilityNodeInfo?,
        matches: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (child == null) return null
        return child.find(matches)
    }
}
