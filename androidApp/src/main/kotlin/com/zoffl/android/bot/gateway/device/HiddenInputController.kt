package com.zoffl.android.bot.gateway.device

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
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

    private fun isBackPress(action: HiddenInputAction): Boolean =
        action is HiddenInputAction.Press && action.action == "back"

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
            cancelHiddenGesture(displayId, action.x2, action.y2)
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
    ): Result<Unit, DeviceError> = when (result) {
        is Result.Failure -> result
        is Result.Success -> restored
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

    private fun firstPackageOnDisplay(running: List<RunningTaskSummary>, displayId: Int): String? =
        running.firstOrNull { hasTopActivityOnDisplay(it, displayId) }?.topActivity?.packageName

    private fun hasTopActivityOnDisplay(task: RunningTaskSummary, displayId: Int): Boolean =
        task.displayId == displayId && task.topActivity != null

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
            return renewHiddenInputFocus(context, displays, owner, display.displayId, focusedPackage)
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

    private suspend fun restoreInput(previous: String, enabled: String): Result<Unit, DeviceError> {
        if (previous.isNotEmpty() && previous != "null" && inputMethod == shell.command("settings", "get", "secure", "default_input_method").getOrElse { return Result.Failure(it) }.trim()) {
            shell.command("ime", "set", previous).handleFailure { return Result.Failure(it) }
        }
        if (!enabled.split(":").contains(inputMethod)) shell.command("ime", "disable", inputMethod).handleFailure { return Result.Failure(it) }
        return Result.Success(Unit)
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
}
