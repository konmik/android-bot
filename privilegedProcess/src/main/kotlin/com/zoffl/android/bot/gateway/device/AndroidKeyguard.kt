package com.zoffl.android.bot.gateway.device

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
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
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.runQuietly
import java.nio.CharBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private val SIM_LOCKED_STATES = setOf(
    TelephonyManager.SIM_STATE_PIN_REQUIRED,
    TelephonyManager.SIM_STATE_PUK_REQUIRED,
)

class AndroidKeyguard(
    private val context: Context,
    private val shell: HiddenShell,
    private val dispatchers: AppDispatchers,
) {
    private val automation = AtomicReference<UiAutomation?>(null)

    suspend fun isUserForeground(): Result<Boolean, DeviceError> = runKeyguardIo { context.getSystemService(UserManager::class.java).isUserForeground }
    suspend fun isAwake(): Result<Boolean, DeviceError> = runKeyguardIo { defaultDisplay()?.state == Display.STATE_ON }
    suspend fun isDeviceSecure(): Result<Boolean, DeviceError> = runKeyguardIo { queryTrustManager("isDeviceSecure") }
    suspend fun isUnlocked(): Result<Boolean, DeviceError> = runKeyguardIo { isUnlockedBlocking() }
    suspend fun wake(): Result<Boolean, DeviceError> = runKeyguardIo { wakeBlocking() }

    suspend fun dismiss(): Result<Boolean, DeviceError> {
        currentCoroutineContext().ensureActive()
        val foreground = isUserForeground().getOrElse { return Result.Failure(it) }
        if (!foreground) return Result.Success(false)
        val response = shell.run("wm", "dismiss-keyguard")
        return Result.Success(response is Result.Success && response.value.isBlank())
    }

    @SuppressLint("PrivateApi")
    suspend fun connect(): Result<Boolean, DeviceError> = withContext(dispatchers.io) {
        currentCoroutineContext().ensureActive()
        val physical = runKeyguardBlocking { defaultDisplay() }.getOrElse { return@withContext Result.Failure(it) }
            ?: return@withContext Result.Success(false)
        connectToDisplay(physical)
    }

    suspend fun close() {
        val client = automation.getAndSet(null) ?: return
        withContext(dispatchers.io) {
            destroyQuietly(client)
        }
    }

    suspend fun hasControls(kind: CredentialKind): Result<Boolean, DeviceError> = runKeyguardIo { hasControlsBlocking(kind) }
    suspend fun hasPinSubmit(): Result<Boolean, DeviceError> = runKeyguardIo { findPinSubmitButton() != null }
    suspend fun pressDigit(digit: Char): Result<Boolean, DeviceError> = runKeyguardIo { pressDigitBlocking(digit) }
    suspend fun focusPassword(): Result<Boolean, DeviceError> = runKeyguardIo { focusPasswordBlocking() }
    suspend fun isPasswordFocused(): Result<Boolean, DeviceError> = runKeyguardIo { isPasswordFocusedBlocking() }
    suspend fun setPassword(secret: CharArray): Result<Boolean, DeviceError> = runKeyguardIo { setPasswordBlocking(secret) }
    suspend fun submit(kind: CredentialKind): Result<Boolean, DeviceError> = runKeyguardIo { submitBlocking(kind) }

    private suspend fun <T> runKeyguardIo(block: () -> T): Result<T, DeviceError> = withContext(dispatchers.io) {
        currentCoroutineContext().ensureActive()
        runKeyguardBlocking(block)
    }

    private suspend fun <T> runKeyguardBlocking(block: () -> T): Result<T, DeviceError> = try {
        Result.Success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(keyguardError(error, "Keyguard operation failed."))
    } catch (error: LinkageError) {
        Result.Failure(keyguardError(error, "Keyguard API unavailable."))
    }

    private fun keyguardError(error: Throwable, fallback: String): DeviceError =
        DeviceError("screen_unlock_failed", error.message ?: fallback)

    @SuppressLint("PrivateApi")
    private suspend fun connectToDisplay(physical: Display): Result<Boolean, DeviceError> {
        destroyQuietly(automation.getAndSet(null))
        val client = runKeyguardBlocking { createAutomationClient(physical) }
            .getOrElse { return Result.Failure(it) }
        return connectAutomationClient(client)
    }

    @SuppressLint("PrivateApi")
    private fun createAutomationClient(physical: Display): UiAutomation {
        val connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
        return UiAutomation::class.java
            .getConstructor(Context::class.java, Class.forName("android.app.IUiAutomationConnection"))
            .newInstance(context.createDisplayContext(physical), connection)
    }

    @SuppressLint("PrivateApi")
    private suspend fun connectAutomationClient(client: UiAutomation): Result<Boolean, DeviceError> {
        var stored = false
        return try {
            withCancellationAbort({ destroyQuietly(client) }) {
                openAutomationConnection(client)
                stored = storeAutomationIfActive(client)
                Result.Success(stored)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            Result.Failure(keyguardError(error, "Could not connect UI automation."))
        } catch (error: LinkageError) {
            Result.Failure(keyguardError(error, "UI automation API unavailable."))
        } finally {
            destroyIfUnstored(stored, client)
        }
    }

    private fun destroyIfUnstored(stored: Boolean, client: UiAutomation) {
        if (!stored) destroyQuietly(client)
    }

    @SuppressLint("PrivateApi")
    private fun openAutomationConnection(client: UiAutomation) {
        UiAutomation::class.java.getMethod("connectWithTimeout", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            .invoke(client, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES, 3_000L)
        client.serviceInfo = client.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
    }

    private suspend fun storeAutomationIfActive(client: UiAutomation): Boolean {
        if (!currentCoroutineContext().isActive) return false
        destroyQuietly(automation.getAndSet(client))
        return retainAutomationIfActive(client)
    }

    private suspend fun retainAutomationIfActive(client: UiAutomation): Boolean {
        if (currentCoroutineContext().isActive) return true
        clearStoredAutomation(client)
        return false
    }

    private fun clearStoredAutomation(client: UiAutomation) {
        if (automation.compareAndSet(client, null)) destroyQuietly(client)
    }

    private fun destroyQuietly(client: UiAutomation?) {
        if (client == null) return
        runQuietly { UiAutomation::class.java.getMethod("destroy").invoke(client) }
    }

    private fun userId() = Context::class.java.getMethod("getUserId").invoke(context) as Int
    private fun defaultDisplay() = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

    @SuppressLint("PrivateApi")
    private fun systemService(name: String, type: Class<*>): Any {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getServiceOrThrow", String::class.java).invoke(null, name)
        return Class.forName($$"$${type.name}$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder) as Any
    }

    @SuppressLint("PrivateApi")
    private fun isKeyguardLocked(): Boolean {
        val type = Class.forName("android.view.IWindowManager")
        return type.getMethod("isKeyguardLocked").invoke(systemService("window", type)) as Boolean
    }

    @SuppressLint("PrivateApi")
    private fun queryTrustManager(method: String): Boolean {
        val type = Class.forName("android.app.trust.ITrustManager")
        return type.getMethod(method, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(systemService("trust", type), userId(), Context.DEVICE_ID_DEFAULT) as Boolean
    }

    private fun wakeBlocking(): Boolean {
        if (!context.getSystemService(UserManager::class.java).isUserForeground) return false
        PowerManager::class.java.getMethod("wakeUp", Long::class.javaPrimitiveType)
            .invoke(context.getSystemService(PowerManager::class.java), SystemClock.uptimeMillis())
        return true
    }

    private fun isUnlockedBlocking(): Boolean =
        isForegroundAwake() && !queryTrustManager("isDeviceLocked") && !isKeyguardLocked()

    private fun isForegroundAwake(): Boolean =
        context.getSystemService(UserManager::class.java).isUserForeground && defaultDisplay()?.state == Display.STATE_ON

    private fun hasControlsBlocking(kind: CredentialKind): Boolean = when (kind) {
        CredentialKind.Pin -> hasPinPad()
        CredentialKind.Password -> hasPasswordField()
        CredentialKind.None -> false
    }

    private fun hasPinPad(): Boolean = findActivePinPad() != null

    private fun hasPasswordField(): Boolean = findActivePasswordField() != null

    private fun focusPasswordBlocking(): Boolean {
        val field = findActivePasswordField() ?: return false
        return focusPasswordField(field)
    }

    private fun focusPasswordField(field: AccessibilityNodeInfo): Boolean = when {
        field.isFocused -> true
        else -> field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    private fun isPasswordFocusedBlocking(): Boolean {
        val field = findActivePasswordField() ?: return false
        return field.isFocused
    }

    private fun setPasswordBlocking(secret: CharArray): Boolean {
        val field = findActivePasswordField() ?: return false
        return setFocusedPassword(field, secret)
    }

    private fun setFocusedPassword(field: AccessibilityNodeInfo, secret: CharArray): Boolean {
        if (!field.isFocused) return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, CharBuffer.wrap(secret)) }
        return try { field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) } finally { args.clear() }
    }

    private fun pressDigitBlocking(digit: Char): Boolean {
        val pad = findActivePinPad() ?: return false
        return clickDigitKey(pad, digit)
    }

    private fun clickDigitKey(pad: AccessibilityNodeInfo, digit: Char): Boolean {
        val key = findDigitKey(pad, digit) ?: return false
        return key.click()
    }

    private fun findDigitKey(pad: AccessibilityNodeInfo, digit: Char): AccessibilityNodeInfo? {
        if (pad.viewIdResourceName == "com.android.systemui:id/keyguard_pin_view") {
            return pad.findSystemUiControl("key$digit")
        }
        return findLabeledDigitKey(pad, digit)
    }

    private fun findLabeledDigitKey(pad: AccessibilityNodeInfo, digit: Char): AccessibilityNodeInfo? {
        val label = pad.findSystemUiNode { matchesDigitLabel(it, digit) } ?: return null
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
        kind == CredentialKind.Password && submitPassword()

    private fun clickPinSubmit(): Boolean {
        val button = findPinSubmitButton() ?: return false
        return button.click()
    }

    private fun submitPassword(): Boolean {
        val field = findActivePasswordField() ?: return false
        return submitFocusedPassword(field)
    }

    private fun submitFocusedPassword(field: AccessibilityNodeInfo): Boolean =
        field.isFocused && field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)

    private fun findKeyguardNode(select: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (!isKeyguardActive()) return null
        val windows = automation.get()?.windows ?: return null
        return findInFocusedOrSystemWindows(windows, select)
    }

    private fun isKeyguardActive(): Boolean =
        isForegroundAwake() && isKeyguardLocked() && queryTrustManager("isDeviceLocked")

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

    private fun isFocusedSystemWindow(window: AccessibilityWindowInfo): Boolean =
        isDefaultSystemWindow(window) && window.isFocused

    private fun isDefaultSystemWindow(window: AccessibilityWindowInfo): Boolean =
        window.displayId == Display.DEFAULT_DISPLAY && window.type == AccessibilityWindowInfo.TYPE_SYSTEM

    private fun systemUiRoot(window: AccessibilityWindowInfo): AccessibilityNodeInfo? {
        val node = window.root ?: return null
        return systemUiNode(node)
    }

    private fun systemUiNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        if (node.packageName == "com.android.systemui") node else null

    private fun findActivePinPad(): AccessibilityNodeInfo? = findKeyguardNode(::findUnlockedPinPad)

    private fun findUnlockedPinPad(rootNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val pad = rootNode.findSystemUiControl("keyguard_pin_view", "pin_pad_grid") ?: return null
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

    private fun findPinSubmitButton(): AccessibilityNodeInfo? = findActivePinPad()?.findSystemUiControl("key_enter")

    private fun findActivePasswordField(): AccessibilityNodeInfo? = findKeyguardNode(::findPasswordField)

    private fun findPasswordField(rootNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val field = rootNode.findSystemUiControl("passwordEntry", "bouncer_text_entry") ?: return null
        return editablePasswordField(field)
    }

    private fun editablePasswordField(field: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (!field.isEditable) return null
        return verifiedPasswordField(field)
    }

    private fun verifiedPasswordField(field: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        if (field.isPassword) field else null

    private fun AccessibilityNodeInfo.click(): Boolean =
        isEnabled && clickEnabled()

    private fun AccessibilityNodeInfo.clickEnabled(): Boolean =
        isVisibleToUser && clickVisible()

    private fun AccessibilityNodeInfo.clickVisible(): Boolean =
        isClickable && performAction(AccessibilityNodeInfo.ACTION_CLICK)

    private fun AccessibilityNodeInfo.findSystemUiControl(vararg viewIdNames: String): AccessibilityNodeInfo? {
        val ids = viewIdNames.mapTo(HashSet(viewIdNames.size)) { "com.android.systemui:id/$it" }
        return findSystemUiNode { node -> matchesControl(node, ids) }
    }

    private fun matchesControl(node: AccessibilityNodeInfo, ids: Set<String>): Boolean =
        node.isEnabled && matchesVisibleControl(node, ids)

    private fun matchesVisibleControl(node: AccessibilityNodeInfo, ids: Set<String>): Boolean =
        node.isVisibleToUser && node.viewIdResourceName in ids

    private fun AccessibilityNodeInfo.findSystemUiNode(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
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
        return child.findSystemUiNode(matches)
    }
}
