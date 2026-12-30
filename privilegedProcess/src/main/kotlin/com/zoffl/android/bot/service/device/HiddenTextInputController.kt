package com.zoffl.android.bot.service.device

import android.content.ComponentName
import android.os.Build
import android.os.SystemClock
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenInputFocus
import com.zoffl.android.bot.gateway.device.HiddenInputLease
import com.zoffl.android.bot.gateway.device.HiddenInputProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenOwnerDisplay
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.InputRecoveryData
import com.zoffl.android.bot.gateway.device.InputSessionPoll
import com.zoffl.android.bot.gateway.device.InputSubmitResult
import com.zoffl.android.bot.gateway.device.RunningTaskSummary
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class HiddenTextInputController(
    private val tasks: HiddenTasks,
    private val displays: HiddenDisplaySession,
    private val shell: HiddenShell,
    private val inputProvider: HiddenInputProviderGateway,
    private val focus: HiddenInputFocus,
    private val dispatchers: AppDispatchers,
) {
    private data class OwnershipTarget(
        val owner: String,
        val expectedGeneration: Long?,
        val virtualOnly: Boolean,
    )

    private data class SoftwareInputSettings(
        val currentInputMethod: String,
        val previousInputMethod: String,
        val enabledInputMethods: String,
    )

    private sealed interface InputOperation {
        data class TypeText(val text: String) : InputOperation
        data object EditorAction : InputOperation
    }

    private data class TextInputRequest(
        val target: OwnershipTarget,
        val lease: HiddenInputLease,
        val operation: InputOperation,
        val appPackage: String,
    )

    private data class ActiveInputSession(
        val displayId: Int,
        val focusedPackage: String,
        val afterSession: Long,
    )

    suspend fun typeText(
        owner: String,
        expectedGeneration: Long?,
        virtualOnly: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        lease: HiddenInputLease,
        text: String,
        appPackage: String,
    ): Result<Unit, DeviceError> {
        val target = OwnershipTarget(owner, expectedGeneration, virtualOnly)
        val request = TextInputRequest(target, lease, InputOperation.TypeText(text), appPackage)
        return executeGuardedTextInput(request, expectedGeometry)
    }

    suspend fun performEditorAction(
        owner: String,
        expectedGeneration: Long?,
        virtualOnly: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        lease: HiddenInputLease,
        appPackage: String,
    ): Result<Unit, DeviceError> {
        val target = OwnershipTarget(owner, expectedGeneration, virtualOnly)
        val request = TextInputRequest(target, lease, InputOperation.EditorAction, appPackage)
        return executeGuardedTextInput(request, expectedGeometry)
    }

    suspend fun recoverInput(appPackage: String): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        val saved = inputProvider.readRecovery(appPackage).getOrElse { return@withContext Result.Failure(it) }
            ?: return@withContext Result.Success(Unit)
        recoverSavedInput(appPackage, saved).handleFailure { return@withContext Result.Failure(it) }
        inputProvider.clearRecovery(appPackage)
    }

    private suspend fun executeGuardedTextInput(
        request: TextInputRequest,
        expectedGeometry: HiddenDisplayGeometry?,
    ): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        val target = request.target
        val display = displays.resolveDisplayForInput(
            target.owner,
            target.expectedGeneration,
            target.virtualOnly,
            expectedGeometry,
            isTextInput = true,
        ).getOrElse { return@withContext Result.Failure(it) }
        runTextOrEditorInput(request, display).handleFailure { return@withContext Result.Failure(it) }
        if (!display.isVirtual) Result.Success(Unit)
        else displays.verifyDisplayOwnership(target.owner, target.expectedGeneration, target.virtualOnly)
    }

    private suspend fun runTextOrEditorInput(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
    ): Result<Unit, DeviceError> {
        if (display.isVirtual && Build.VERSION.SDK_INT >= 35) {
            return prepareAndSubmitInput(request, display, useVirtualDeviceIme = true, currentInputMethod = "")
        }
        val settings = readSoftwareInputSettings(request.appPackage).getOrElse { return Result.Failure(it) }
        return runWithSoftwareRecovery(request, display, settings)
    }

    private suspend fun runWithSoftwareRecovery(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        settings: SoftwareInputSettings,
    ): Result<Unit, DeviceError> {
        var recoveryMayExist = true
        val restored: Result<Unit, DeviceError>
        val result = try {
            val prepared = inputProvider.prepareRecovery(request.appPackage, settings.previousInputMethod, settings.enabledInputMethods)
            recoveryMayExist = prepared is Result.Success
            runPreparedSoftwareInput(prepared, request, display, settings)
        } finally {
            restored = restoreIfPrepared(recoveryMayExist, request.appPackage, settings)
        }
        return combineInputResults(result, restored)
    }

    private suspend fun runPreparedSoftwareInput(
        prepared: Result<Unit, DeviceError>,
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        settings: SoftwareInputSettings,
    ): Result<Unit, DeviceError> = when (prepared) {
        is Result.Failure -> prepared
        is Result.Success -> prepareAndSubmitInput(
            request,
            display,
            useVirtualDeviceIme = false,
            currentInputMethod = settings.currentInputMethod,
        )
    }

    private suspend fun restoreIfPrepared(
        recoveryMayExist: Boolean,
        appPackage: String,
        settings: SoftwareInputSettings,
    ): Result<Unit, DeviceError> = if (recoveryMayExist) {
        restoreAndClearInput(appPackage, settings.previousInputMethod, settings.enabledInputMethods)
    } else {
        Result.Success(Unit)
    }

    private suspend fun readSoftwareInputSettings(appPackage: String): Result<SoftwareInputSettings, DeviceError> {
        val current = readSecureSetting("default_input_method").getOrElse { return Result.Failure(it) }
        val previous = resolvePreviousInputMethod(appPackage, current).getOrElse { return Result.Failure(it) }
        val enabled = readSecureSetting("enabled_input_methods").getOrElse { return Result.Failure(it) }
        return Result.Success(SoftwareInputSettings(current, previous, enabled))
    }

    private suspend fun readSecureSetting(key: String): Result<String, DeviceError> =
        shell.run("settings", "get", "secure", key).map { it.trim() }

    private suspend fun resolvePreviousInputMethod(appPackage: String, currentInputMethod: String): Result<String, DeviceError> {
        if ((inputMethodFor(appPackage) != currentInputMethod) || Build.VERSION.SDK_INT < 35) return Result.Success(currentInputMethod)
        val saved = readSecureSetting("default_device_input_method").getOrElse { return Result.Failure(it) }
        return Result.Success(if (saved.isNotEmpty() && saved != "null") saved else currentInputMethod)
    }

    private suspend fun restoreAndClearInput(
        appPackage: String,
        previousInputMethod: String,
        enabledInputMethods: String,
    ): Result<Unit, DeviceError> = withContext(NonCancellable) {
        restoreInput(appPackage, previousInputMethod, enabledInputMethods).handleFailure { return@withContext Result.Failure(it) }
        inputProvider.clearRecovery(appPackage)
    }

    private fun combineInputResults(
        result: Result<Unit, DeviceError>,
        restored: Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> = when (result) {
        is Result.Failure -> result
        is Result.Success -> restored
    }

    private suspend fun prepareAndSubmitInput(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        useVirtualDeviceIme: Boolean,
        currentInputMethod: String,
    ): Result<Unit, DeviceError> {
        val focusedPackage = findFocusedPackage(display.displayId).getOrElse { return Result.Failure(it) }
        val previousSession = activateSoftwareInputMethod(request.appPackage, useVirtualDeviceIme, currentInputMethod)
            .getOrElse { return Result.Failure(it) }
        val session = ActiveInputSession(display.displayId, focusedPackage, previousSession)
        ensureVirtualInputFocus(request, display, session).handleFailure { return Result.Failure(it) }
        return pollAndSubmitInput(request, session)
    }

    private suspend fun findFocusedPackage(displayId: Int): Result<String, DeviceError> {
        val running = tasks.listRunningTasks().getOrElse { return Result.Failure(it) }
        val packageName = firstPackageOnDisplay(running, displayId)
            ?: return Result.Failure(DeviceError("not_found", "not_found"))
        return Result.Success(packageName)
    }

    private fun firstPackageOnDisplay(running: List<RunningTaskSummary>, displayId: Int): String? =
        findActiveTaskOnDisplay(running, displayId)?.let(::taskPackageName)

    private fun taskPackageName(task: RunningTaskSummary): String? = task.topActivity?.packageName

    private fun findActiveTaskOnDisplay(running: List<RunningTaskSummary>, displayId: Int): RunningTaskSummary? {
        for (task in running) {
            if (isActiveTaskOnDisplay(task, displayId)) return task
        }
        return null
    }

    private fun isActiveTaskOnDisplay(task: RunningTaskSummary, displayId: Int): Boolean =
        (task.displayId == displayId) and hasTopActivity(task)

    private fun hasTopActivity(task: RunningTaskSummary): Boolean = task.topActivity != null

    private suspend fun activateSoftwareInputMethod(
        appPackage: String,
        useVirtualDeviceIme: Boolean,
        currentInputMethod: String,
    ): Result<Long, DeviceError> {
        if (useVirtualDeviceIme) return Result.Success(-1L)
        val previousSession = readInputGenerationBeforeSwitch(appPackage, currentInputMethod).getOrElse { return Result.Failure(it) }
        enableAndSelectInputMethod(appPackage, currentInputMethod).handleFailure { return Result.Failure(it) }
        return Result.Success(previousSession)
    }

    private suspend fun readInputGenerationBeforeSwitch(appPackage: String, currentInputMethod: String): Result<Long, DeviceError> {
        if (inputMethodFor(appPackage) == currentInputMethod) return Result.Success(-1L)
        return inputProvider.readInputSessionGeneration(appPackage)
    }

    private suspend fun enableAndSelectInputMethod(appPackage: String, currentInputMethod: String): Result<Unit, DeviceError> {
        val inputMethod = inputMethodFor(appPackage)
        shell.run("ime", "enable", inputMethod).handleFailure { return Result.Failure(it) }
        if (inputMethod != currentInputMethod) shell.run("ime", "set", inputMethod).handleFailure { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private suspend fun ensureVirtualInputFocus(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        session: ActiveInputSession,
    ): Result<Unit, DeviceError> {
        if (!display.isVirtual) return Result.Success(Unit)
        verifyOwnership(request.target).handleFailure { return Result.Failure(it) }
        val before = inputProvider.pollSession(
            request.appPackage,
            session.displayId,
            session.focusedPackage,
            request.lease.inputOwner,
            request.lease.inputLease,
            session.afterSession,
        )
        if (!needsFocusRenewal(before, session.afterSession)) return Result.Success(Unit)
        return renewVirtualFocus(request.target, session)
    }

    private suspend fun renewVirtualFocus(target: OwnershipTarget, session: ActiveInputSession): Result<Unit, DeviceError> =
        focus.renewDisplayFocus(session.displayId, session.focusedPackage) { verifyOwnership(target) }

    private suspend fun verifyOwnership(target: OwnershipTarget): Result<Unit, DeviceError> =
        displays.verifyDisplayOwnership(target.owner, target.expectedGeneration, target.virtualOnly)

    private fun needsFocusRenewal(before: Result<InputSessionPoll, DeviceError>, previousSession: Long): Boolean {
        if (before is Result.Failure) return true
        val sessionId = (before as Result.Success).value.sessionId ?: return true
        return sessionId <= previousSession
    }

    private suspend fun pollAndSubmitInput(
        request: TextInputRequest,
        session: ActiveInputSession,
    ): Result<Unit, DeviceError> {
        while (SystemClock.uptimeMillis() < request.lease.inputDeadline) {
            currentCoroutineContext().ensureActive()
            val outcome = tryInputStep(request, session)
            if (outcome != null) return outcome
            delay(50.milliseconds)
        }
        return Result.Failure(DeviceError("cancelled", "The input lease expired before the editor was ready."))
    }

    private suspend fun tryInputStep(
        request: TextInputRequest,
        session: ActiveInputSession,
    ): Result<Unit, DeviceError>? {
        val sessionId = pollInputSession(request, session).getOrElse { return Result.Failure(it) }
        if (sessionId == null || sessionId <= session.afterSession) return null
        return submitToInputSession(request, session, sessionId)
    }

    private suspend fun pollInputSession(
        request: TextInputRequest,
        session: ActiveInputSession,
    ): Result<Long?, DeviceError> = when (
        val found = inputProvider.pollSession(
            request.appPackage,
            session.displayId,
            session.focusedPackage,
            request.lease.inputOwner,
            request.lease.inputLease,
            session.afterSession,
        )
    ) {
        is Result.Success -> Result.Success(found.value.sessionId)
        is Result.Failure -> mapSessionPollError(found)
    }

    private fun mapSessionPollError(failure: Result.Failure<DeviceError>): Result<Long?, DeviceError> {
        if (failure.error.code in PENDING_INPUT_CODES) return Result.Success(null)
        return if (failure.error.code == "not_found") {
            Result.Failure(DeviceError("not_found", "Tap an editable input field before entering text"))
        } else {
            failure
        }
    }

    private suspend fun submitToInputSession(
        request: TextInputRequest,
        session: ActiveInputSession,
        sessionId: Long,
    ): Result<Unit, DeviceError>? {
        val submitted = when (val operation = request.operation) {
            is InputOperation.TypeText -> inputProvider.typeText(
                request.appPackage,
                session.displayId,
                session.focusedPackage,
                request.lease.inputOwner,
                request.lease.inputLease,
                session.afterSession,
                sessionId,
                operation.text,
            )
            InputOperation.EditorAction -> inputProvider.performEditorAction(
                request.appPackage,
                session.displayId,
                session.focusedPackage,
                request.lease.inputOwner,
                request.lease.inputLease,
                session.afterSession,
                sessionId,
            )
        }
        return when (submitted) {
            is Result.Success -> if (submitted.value == InputSubmitResult.Performed) Result.Success(Unit) else null
            is Result.Failure -> submitted
        }
    }

    private suspend fun recoverSavedInput(appPackage: String, saved: InputRecoveryData): Result<Unit, DeviceError> {
        if (saved.previousInputMethod.isEmpty()) return Result.Success(Unit)
        val current = readSecureSetting("default_input_method").getOrElse { return Result.Failure(it) }
        return if (inputMethodFor(appPackage) == current) {
            restoreInput(appPackage, saved.previousInputMethod, saved.enabledInputMethods)
        } else {
            disableInputMethodIfUnused(appPackage, saved.enabledInputMethods)
        }
    }

    private suspend fun disableInputMethodIfUnused(appPackage: String, enabledInputMethods: String): Result<Unit, DeviceError> {
        val inputMethod = inputMethodFor(appPackage)
        if (enabledInputMethods.split(":").contains(inputMethod)) return Result.Success(Unit)
        return shell.run("ime", "disable", inputMethod).map {}
    }

    private suspend fun restoreInput(appPackage: String, previousInputMethod: String, enabledInputMethods: String): Result<Unit, DeviceError> {
        val inputMethod = inputMethodFor(appPackage)
        if (previousInputMethod.isNotEmpty() && previousInputMethod != "null") {
            val current = readSecureSetting("default_input_method").getOrElse { return Result.Failure(it) }
            if (inputMethod == current) shell.run("ime", "set", previousInputMethod).handleFailure { return Result.Failure(it) }
        }
        if (!enabledInputMethods.split(":").contains(inputMethod)) {
            shell.run("ime", "disable", inputMethod).handleFailure { return Result.Failure(it) }
        }
        return Result.Success(Unit)
    }

    private fun inputMethodFor(appPackage: String): String =
        ComponentName(appPackage, IME_CLASS_NAME).flattenToShortString()

    private companion object {
        const val IME_CLASS_NAME = "com.zoffl.android.bot.AdbInputMethod"
        val PENDING_INPUT_CODES = setOf("input_pending", "stale_input")
    }
}
