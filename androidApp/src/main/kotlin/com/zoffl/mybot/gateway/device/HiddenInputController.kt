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
    private data class PreparedInputState(
        val deviceInput: Boolean,
        val current: String,
        val previous: String,
        val enabled: String,
    )

    suspend fun perform(
        owner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        action: HiddenInputAction,
    ): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        performOnIo(owner, expectedGeneration, strictVirtual, expectedGeometry, action)
    }

    private suspend fun performOnIo(
        owner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        action: HiddenInputAction,
    ): Result<Unit, DeviceError> {
        val display = displays.resolveDisplayForInput(owner, expectedGeneration, strictVirtual, expectedGeometry, isTextAction(action))
            .getOrElse { return Result.Failure(it) }
        executeAction(owner, display, action).handleFailure { return Result.Failure(it) }
        return guardAfterAction(owner, display, action)
    }

    private fun isTextAction(action: HiddenInputAction): Boolean =
        action is HiddenInputAction.TypeText || action is HiddenInputAction.EditorAction

    private suspend fun executeAction(
        owner: String,
        display: HiddenOwnerDisplay,
        action: HiddenInputAction,
    ): Result<Unit, DeviceError> = when (action) {
        is HiddenInputAction.Swipe -> performSwipe(owner, display, action)
        is HiddenInputAction.Press -> performPress(display, action)
        is HiddenInputAction.TypeText -> enterText(owner, display, "type", action.inputOwner, action.inputLease, action.inputDeadline, action.value)
        is HiddenInputAction.EditorAction -> enterText(owner, display, "editor-action", action.inputOwner, action.inputLease, action.inputDeadline, null)
    }

    private suspend fun guardAfterAction(
        owner: String,
        display: HiddenOwnerDisplay,
        action: HiddenInputAction,
    ): Result<Unit, DeviceError> {
        if (!shouldGuardAfterAction(display, action)) return Result.Success(Unit)
        return displays.guardOwner(owner)
    }

    private fun shouldGuardAfterAction(display: HiddenOwnerDisplay, action: HiddenInputAction): Boolean =
        display.isVirtual && !isBackPress(action)

    private fun isBackPress(action: HiddenInputAction): Boolean {
        if (action !is HiddenInputAction.Press) return false
        return action.action == "back"
    }

    private suspend fun performSwipe(
        owner: String,
        display: HiddenOwnerDisplay,
        action: HiddenInputAction.Swipe,
    ): Result<Unit, DeviceError> {
        if (!isSwipeInBounds(action, display.geometry)) {
            return Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
        }
        if (display.isVirtual) displays.guardOwner(owner).handleFailure { return Result.Failure(it) }
        val performed = shell.command(
            "input", "-d", display.displayId.toString(), "swipe",
            action.x.toString(), action.y.toString(), action.x2.toString(), action.y2.toString(), action.durationMs.toString(),
        )
        return finishSwipe(display.displayId, action, performed)
    }

    private fun finishSwipe(
        displayId: Int,
        action: HiddenInputAction.Swipe,
        performed: Result<String, DeviceError>,
    ): Result<Unit, DeviceError> {
        if (performed is Result.Failure) {
            cancelGesture(displayId, action.x2, action.y2)
            return performed
        }
        return Result.Success(Unit)
    }

    private fun isSwipeInBounds(action: HiddenInputAction.Swipe, geom: HiddenDisplayGeometry): Boolean =
        isPointInBounds(action.x, action.y, geom) && isPointInBounds(action.x2, action.y2, geom)

    private fun isPointInBounds(x: Float, y: Float, geom: HiddenDisplayGeometry): Boolean =
        isCoordInRange(x, geom.screenWidth) && isCoordInRange(y, geom.screenHeight)

    private fun isCoordInRange(value: Float, limit: Int): Boolean =
        value.isFinite() && value >= 0 && value < limit

    private suspend fun performPress(
        display: HiddenOwnerDisplay,
        action: HiddenInputAction.Press,
    ): Result<Unit, DeviceError> {
        if (display.displayId != 0 && action.action != "back") {
            return Result.Failure(DeviceError("unsupported_action", "unsupported_action"))
        }
        return sendPressCommand(display.displayId, action.action).map {}
    }

    private suspend fun sendPressCommand(displayId: Int, name: String): Result<String, DeviceError> {
        val statusBarCommand = STATUS_BAR_COMMANDS[name]
        if (statusBarCommand != null) return shell.command("cmd", "statusbar", statusBarCommand)
        val key = KEYEVENT_CODES[name]
            ?: return Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
        return shell.command("input", "-d", displayId.toString(), "keyevent", key)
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
        val state = prepareInputState(display).getOrElse { return Result.Failure(it) }
        var restored: Result<Unit, DeviceError> = Result.Success(Unit)
        val result = try {
            runInputLoop(owner, display, state.deviceInput, state.current, operation, inputOwner, inputLease, inputDeadline, value)
        } finally {
            if (!state.deviceInput) {
                restored = restoreAndClearInput(state.previous, state.enabled)
            }
        }
        return combineInputResults(result, restored)
    }

    private suspend fun prepareInputState(display: HiddenOwnerDisplay): Result<PreparedInputState, DeviceError> {
        if (display.isVirtual && Build.VERSION.SDK_INT >= 35) {
            return Result.Success(PreparedInputState(true, "", "", ""))
        }
        return prepareSoftwareInputState()
    }

    private suspend fun prepareSoftwareInputState(): Result<PreparedInputState, DeviceError> {
        val current = readSecureSetting("default_input_method").getOrElse { return Result.Failure(it) }
        val previous = resolvePreviousInputMethod(current).getOrElse { return Result.Failure(it) }
        val enabled = readSecureSetting("enabled_input_methods").getOrElse { return Result.Failure(it) }
        return registerRecoveryState(current, previous, enabled)
    }

    private suspend fun registerRecoveryState(
        current: String,
        previous: String,
        enabled: String,
    ): Result<PreparedInputState, DeviceError> {
        val recovery = Bundle().apply { putString("previous", previous); putString("enabled", enabled) }
        inputProvider.call(inputProviderUri, "prepare", null, recovery).handleFailure { return Result.Failure(it) }
        return Result.Success(PreparedInputState(false, current, previous, enabled))
    }

    private suspend fun readSecureSetting(key: String): Result<String, DeviceError> =
        shell.command("settings", "get", "secure", key).map { it.trim() }

    private suspend fun resolvePreviousInputMethod(current: String): Result<String, DeviceError> {
        if (inputMethod != current || Build.VERSION.SDK_INT < 35) return Result.Success(current)
        val saved = readSecureSetting("default_device_input_method").getOrElse { return Result.Failure(it) }
        return Result.Success(pickSavedOrCurrent(saved, current))
    }

    private fun pickSavedOrCurrent(saved: String, current: String): String =
        if (saved.isNotEmpty() && saved != "null") saved else current

    private suspend fun restoreAndClearInput(previous: String, enabled: String): Result<Unit, DeviceError> =
        withContext(NonCancellable) {
            restoreAndClearInputBlocking(previous, enabled)
        }

    private suspend fun restoreAndClearInputBlocking(previous: String, enabled: String): Result<Unit, DeviceError> {
        restoreInput(previous, enabled).handleFailure { return Result.Failure(it) }
        return inputProvider.call(inputProviderUri, "clear", null, Bundle()).map {}
    }

    private fun combineInputResults(
        result: Result<Unit, DeviceError>,
        restored: Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> = if (result is Result.Failure) result else restored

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
        val focusedPackage = findFocusedPackage(display.displayId).getOrElse { return Result.Failure(it) }
        val request = buildSessionRequest(display.displayId, focusedPackage, inputOwner, inputLease)
        val previousSession = activateSoftwareInputMethod(deviceInput, current).getOrElse { return Result.Failure(it) }
        request.putLong("afterSession", previousSession)
        ensureVirtualInputFocus(owner, display, focusedPackage, request, previousSession).handleFailure { return Result.Failure(it) }
        return pollAndSubmitInput(request, previousSession, operation, inputDeadline, value)
    }

    private suspend fun findFocusedPackage(displayId: Int): Result<String, DeviceError> {
        val running = tasks.tasks().getOrElse { return Result.Failure(it) }
        val packageName = firstPackageOnDisplay(running, displayId)
            ?: return Result.Failure(DeviceError("not_found", "not_found"))
        return Result.Success(packageName)
    }

    private fun firstPackageOnDisplay(running: List<RunningTaskSummary>, displayId: Int): String? {
        for (task in running) {
            if (task.displayId == displayId && task.topPackageName != null) return task.topPackageName
        }
        return null
    }

    private fun buildSessionRequest(displayId: Int, focusedPackage: String, inputOwner: String, inputLease: String): Bundle =
        Bundle().apply {
            putInt("displayId", displayId)
            putString("package", focusedPackage)
            putString("inputOwner", inputOwner)
            putString("inputLease", inputLease)
            putString("operation", "session")
        }

    private suspend fun activateSoftwareInputMethod(deviceInput: Boolean, current: String): Result<Long, DeviceError> {
        if (deviceInput) return Result.Success(-1L)
        val previousSession = readGenerationBeforeSwitch(current).getOrElse { return Result.Failure(it) }
        enableAndSelectInputMethod(current).handleFailure { return Result.Failure(it) }
        return Result.Success(previousSession)
    }

    private suspend fun readGenerationBeforeSwitch(current: String): Result<Long, DeviceError> {
        if (inputMethod == current) return Result.Success(-1L)
        val before = inputProvider.call(inputProviderUri, "generation", null, Bundle()).getOrElse { return Result.Failure(it) }
        return Result.Success(readGenerationValue(before))
    }

    private fun readGenerationValue(before: Bundle?): Long = before?.getLong("generation", -1) ?: -1L

    private suspend fun enableAndSelectInputMethod(current: String): Result<Unit, DeviceError> {
        shell.command("ime", "enable", inputMethod).handleFailure { return Result.Failure(it) }
        if (inputMethod != current) shell.command("ime", "set", inputMethod).handleFailure { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private suspend fun ensureVirtualInputFocus(
        owner: String,
        display: HiddenOwnerDisplay,
        focusedPackage: String,
        request: Bundle,
        previousSession: Long,
    ): Result<Unit, DeviceError> {
        if (!display.isVirtual) return Result.Success(Unit)
        displays.guardOwner(owner).handleFailure { return Result.Failure(it) }
        val before = inputProvider.call(inputProviderUri, "input", null, request)
        if (needsFocusRenewal(before, previousSession)) {
            return renewInputFocus(owner, display.displayId, focusedPackage)
        }
        return Result.Success(Unit)
    }

    private fun needsFocusRenewal(before: Result<Bundle?, DeviceError>, previousSession: Long): Boolean {
        if (before is Result.Failure) return true
        val bundle = (before as Result.Success).value ?: return true
        return bundle.getLong("session", -1) <= previousSession
    }

    private suspend fun pollAndSubmitInput(
        request: Bundle,
        previousSession: Long,
        operation: String,
        inputDeadline: Long,
        value: String?,
    ): Result<Unit, DeviceError> {
        while (SystemClock.uptimeMillis() < inputDeadline) {
            currentCoroutineContext().ensureActive()
            val outcome = tryInputStep(request, previousSession, operation, value)
            if (outcome != null) return outcome
            delay(50.milliseconds)
        }
        return Result.Failure(DeviceError("cancelled", "The input lease expired before the editor was ready."))
    }

    private suspend fun tryInputStep(
        request: Bundle,
        previousSession: Long,
        operation: String,
        value: String?,
    ): Result<Unit, DeviceError>? {
        val session = pollInputSession(request).getOrElse { return Result.Failure(it) }
        if (session == null || session.getLong("session") <= previousSession) return null
        return submitToInputSession(request, session.getLong("session"), operation, value)
    }

    private suspend fun pollInputSession(request: Bundle): Result<Bundle?, DeviceError> {
        request.putString("operation", "session")
        request.remove("session")
        return when (val found = inputProvider.call(inputProviderUri, "input", null, request)) {
            is Result.Success -> found
            is Result.Failure -> mapSessionPollError(found)
        }
    }

    private fun mapSessionPollError(failure: Result.Failure<DeviceError>): Result<Bundle?, DeviceError> {
        if (failure.error.code in PENDING_INPUT_CODES) return Result.Success(null)
        return mapUnreadySessionError(failure)
    }

    private fun mapUnreadySessionError(failure: Result.Failure<DeviceError>): Result<Bundle?, DeviceError> =
        if (failure.error.code == "not_found") {
            Result.Failure(DeviceError("not_found", "Tap an editable input field before entering text"))
        } else {
            failure
        }

    private suspend fun submitToInputSession(
        request: Bundle,
        sessionId: Long,
        operation: String,
        value: String?,
    ): Result<Unit, DeviceError>? {
        request.putLong("session", sessionId)
        request.putString("operation", operation)
        if (value != null) request.putString("value", value)
        return mapInputSubmitResult(inputProvider.call(inputProviderUri, "input", null, request))
    }

    private fun mapInputSubmitResult(result: Result<Bundle?, DeviceError>): Result<Unit, DeviceError>? = when (result) {
        is Result.Success -> if (result.value != null) Result.Success(Unit) else Result.Failure(DeviceError("action_failed", "action_failed"))
        is Result.Failure -> if (result.error.code != "stale_input") result else null
    }

    private suspend fun renewInputFocus(owner: String, displayId: Int, packageName: String): Result<Unit, DeviceError> {
        val wrapperClass = Class.forName("android.window.WindowInfosListenerForTest")
        val listenerClass = Class.forName("android.window.WindowInfosListener")
        val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
        val wrapper = wrapperClass.getConstructor().newInstance()
        val consumer = Consumer<Any> { }
        wrapperClass.getMethod("addWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer)
        return try {
            val listener = extractWindowListener(wrapperClass, wrapper)
            renewWindowFocus(owner, listenerClass, listener, displayId, packageName, uid)
        } finally {
            captureResult({}) { wrapperClass.getMethod("removeWindowInfosListener", Consumer::class.java).invoke(wrapper, consumer) }.handleFailure { }
        }
    }

    private fun extractWindowListener(wrapperClass: Class<*>, wrapper: Any): Any {
        val listenersField = wrapperClass.getDeclaredField("mListeners").apply { isAccessible = true }
        return (listenersField.get(wrapper) as Map<*, *>).values.iterator().next()!!
    }

    private suspend fun renewWindowFocus(
        owner: String,
        listenerClass: Class<*>,
        listener: Any,
        displayId: Int,
        packageName: String,
        uid: Int,
    ): Result<Unit, DeviceError> {
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val selected = awaitInputWindow(owner, listenerClass, listener, displayId, packageName, uid)
            .getOrElse { return Result.Failure(it) }
        val token = windowClass.getField("token").get(selected) as IBinder
        val name = windowClass.getField("name").get(selected) as String
        displays.guardOwner(owner).handleFailure { return Result.Failure(it) }
        removeDisplayInputFocus(displayId)
        return reapplyWindowFocus(owner, listenerClass, listener, windowClass, displayId, packageName, uid, token, name)
    }

    private suspend fun awaitInputWindow(
        owner: String,
        listenerClass: Class<*>,
        listener: Any,
        displayId: Int,
        packageName: String,
        uid: Int,
    ): Result<Any, DeviceError> {
        val deadline = SystemClock.uptimeMillis() + 2000
        var latest: Result<Any?, DeviceError> = Result.Success(null)
        while (shouldContinueWindowWait(latest, deadline)) {
            latest = pollInputWindowStep(owner, listenerClass, listener, displayId, packageName, uid)
        }
        return finishInputWindowWait(latest)
    }

    private fun shouldContinueWindowWait(latest: Result<Any?, DeviceError>, deadline: Long): Boolean {
        if (!isPendingWindowResult(latest)) return false
        return isBeforeDeadline(deadline)
    }

    private fun isBeforeDeadline(deadline: Long): Boolean =
        SystemClock.uptimeMillis() < deadline

    private fun isPendingWindowResult(result: Result<Any?, DeviceError>): Boolean {
        if (result !is Result.Success) return false
        return isNullWindow(result.value)
    }

    private fun isNullWindow(value: Any?): Boolean = value == null

    private suspend fun pollInputWindowStep(
        owner: String,
        listenerClass: Class<*>,
        listener: Any,
        displayId: Int,
        packageName: String,
        uid: Int,
    ): Result<Any?, DeviceError> {
        currentCoroutineContext().ensureActive()
        return when (val guarded = displays.guardOwner(owner)) {
            is Result.Failure -> guarded
            is Result.Success -> queryOrDelayInputWindow(listenerClass, listener, displayId, packageName, uid)
        }
    }

    private suspend fun queryOrDelayInputWindow(
        listenerClass: Class<*>,
        listener: Any,
        displayId: Int,
        packageName: String,
        uid: Int,
    ): Result<Any?, DeviceError> {
        val found = queryInputWindow(listenerClass, listener, displayId, packageName, uid)
        if (isPendingWindowResult(found)) delay(50.milliseconds)
        return found
    }

    private fun finishInputWindowWait(latest: Result<Any?, DeviceError>): Result<Any, DeviceError> =
        when (latest) {
            is Result.Failure -> latest
            is Result.Success -> requireFoundWindow(latest.value)
        }

    private fun requireFoundWindow(window: Any?): Result<Any, DeviceError> =
        if (window != null) Result.Success(window)
        else Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))

    private fun queryInputWindow(
        listenerClass: Class<*>,
        listener: Any,
        displayId: Int,
        packageName: String,
        uid: Int,
    ): Result<Any?, DeviceError> {
        val state = listenerClass.getMethod("register").invoke(listener) as Pair<*, *>
        return captureResult({ DeviceError("focus_unavailable", it.message ?: "focus_unavailable") }) {
            selectInputWindow(state.first as Array<*>, displayId, packageName, uid)
        }
    }

    private suspend fun reapplyWindowFocus(
        owner: String,
        listenerClass: Class<*>,
        listener: Any,
        windowClass: Class<*>,
        displayId: Int,
        packageName: String,
        uid: Int,
        token: IBinder,
        name: String,
    ): Result<Unit, DeviceError> = when (val guarded = displays.guardOwner(owner)) {
        is Result.Failure -> guarded
        is Result.Success -> verifyAndFocusWindow(listenerClass, listener, windowClass, displayId, packageName, uid, token, name)
    }

    private fun verifyAndFocusWindow(
        listenerClass: Class<*>,
        listener: Any,
        windowClass: Class<*>,
        displayId: Int,
        packageName: String,
        uid: Int,
        token: IBinder,
        name: String,
    ): Result<Unit, DeviceError> = when (val queried = queryInputWindow(listenerClass, listener, displayId, packageName, uid)) {
        is Result.Failure -> queried
        is Result.Success -> applyFocusIfMatching(queried.value, windowClass, displayId, token, name)
    }

    private fun applyFocusIfMatching(
        current: Any?,
        windowClass: Class<*>,
        displayId: Int,
        token: IBinder,
        name: String,
    ): Result<Unit, DeviceError> {
        if (!matchesWindowToken(current, windowClass, token)) {
            return Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))
        }
        setDisplayFocusedWindow(token, name, displayId)
        return Result.Success(Unit)
    }

    private fun matchesWindowToken(current: Any?, windowClass: Class<*>, token: IBinder): Boolean {
        if (current == null) return false
        return token == windowClass.getField("token").get(current)
    }

    private fun removeDisplayInputFocus(displayId: Int) {
        val txClass = Transaction::class.java
        txClass.getConstructor().newInstance().use { tx ->
            txClass.getMethod("removeCurrentInputFocus", Int::class.javaPrimitiveType).invoke(tx, displayId)
            txClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(tx, true)
        }
    }

    private fun setDisplayFocusedWindow(token: IBinder, name: String, displayId: Int) {
        val txClass = Transaction::class.java
        txClass.getConstructor().newInstance().use { tx ->
            txClass.getMethod("setFocusedWindow", IBinder::class.java, String::class.java, Int::class.javaPrimitiveType)
                .invoke(tx, token, name, displayId)
            txClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(tx, true)
        }
    }

    suspend fun recoverInput(): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        recoverInputOnIo()
    }

    private suspend fun recoverInputOnIo(): Result<Unit, DeviceError> {
        val saved = inputProvider.call(inputProviderUri, "recovery", null, Bundle())
            .getOrElse { return Result.Failure(it) }
            ?: return Result.Success(Unit)
        recoverSavedInput(saved).handleFailure { return Result.Failure(it) }
        return inputProvider.call(inputProviderUri, "clear", null, Bundle()).map {}
    }

    private suspend fun recoverSavedInput(saved: Bundle): Result<Unit, DeviceError> {
        val previous = bundleString(saved, "previous")
        val enabled = bundleString(saved, "enabled")
        if (previous.isEmpty()) return Result.Success(Unit)
        val current = readSecureSetting("default_input_method").getOrElse { return Result.Failure(it) }
        return restoreRecoveredInput(current, previous, enabled)
    }

    private fun bundleString(bundle: Bundle, key: String): String = bundle.getString(key, "").orEmpty()

    private suspend fun restoreRecoveredInput(current: String, previous: String, enabled: String): Result<Unit, DeviceError> {
        if (inputMethod == current) return restoreInput(previous, enabled)
        return disableInputMethodIfUnused(enabled)
    }

    private suspend fun disableInputMethodIfUnused(enabled: String): Result<Unit, DeviceError> {
        if (enabled.split(":").contains(inputMethod)) return Result.Success(Unit)
        return shell.command("ime", "disable", inputMethod).map {}
    }

    private companion object {
        val PENDING_INPUT_CODES = setOf("input_pending", "stale_input")
        val STATUS_BAR_COMMANDS = mapOf(
            "notifications" to "expand-notifications",
            "quick-settings" to "expand-settings",
        )
        val KEYEVENT_CODES = mapOf(
            "back" to "4",
            "home" to "3",
            "recents" to "187",
        )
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
