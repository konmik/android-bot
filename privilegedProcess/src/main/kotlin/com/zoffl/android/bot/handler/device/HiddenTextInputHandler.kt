package com.zoffl.android.bot.handler.device

import android.os.Build
import android.os.SystemClock
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenInputFocus
import com.zoffl.android.bot.gateway.device.HiddenInputLease
import com.zoffl.android.bot.gateway.device.HiddenInputMethodGateway
import com.zoffl.android.bot.gateway.device.HiddenInputProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenOwnerDisplay
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.InputMethodSettings
import com.zoffl.android.bot.gateway.device.InputSubmitResult
import com.zoffl.android.bot.gateway.device.RunningTaskSummary
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HiddenTextInputHandler(
    private val tasks: HiddenTasks,
    private val displays: HiddenDisplaySession,
    private val inputMethod: HiddenInputMethodGateway,
    private val inputProvider: HiddenInputProviderGateway,
    private val focus: HiddenInputFocus,
) {
    private data class OwnershipTarget(
        val owner: String,
        val expectedGeneration: Long?,
        val virtualOnly: Boolean,
    )

    private data class TextInputRequest(
        val target: OwnershipTarget,
        val lease: HiddenInputLease,
        val appPackage: String,
    )

    private data class ActiveInputSession(
        val displayId: Int,
        val focusedPackage: String,
        val afterSession: Long?,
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
        val request = TextInputRequest(OwnershipTarget(owner, expectedGeneration, virtualOnly), lease, appPackage)
        return executeGuardedTextInput(request, expectedGeometry) { session, sessionId ->
            inputProvider.typeText(
                request.appPackage, session.displayId, session.focusedPackage,
                request.lease.inputOwner, request.lease.inputLease, session.afterSession, sessionId, text,
            )
        }
    }

    suspend fun performEditorAction(
        owner: String,
        expectedGeneration: Long?,
        virtualOnly: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        lease: HiddenInputLease,
        appPackage: String,
    ): Result<Unit, DeviceError> {
        val request = TextInputRequest(OwnershipTarget(owner, expectedGeneration, virtualOnly), lease, appPackage)
        return executeGuardedTextInput(request, expectedGeometry) { session, sessionId ->
            inputProvider.performEditorAction(
                request.appPackage, session.displayId, session.focusedPackage,
                request.lease.inputOwner, request.lease.inputLease, session.afterSession, sessionId,
            )
        }
    }

    suspend fun recoverInputMethod(appPackage: String): Result<Unit, DeviceError> {
        val saved = inputProvider.readRecovery(appPackage).getOrElse { return Result.Failure(it) }
            ?: return Result.Success(Unit)
        if (saved.previousInputMethod.isNotEmpty()) {
            inputMethod.restore(appPackage, saved.previousInputMethod, saved.enabledInputMethods)
                .handleFailure { return Result.Failure(it) }
        }
        return inputProvider.clearRecovery(appPackage)
    }

    private suspend fun executeGuardedTextInput(
        request: TextInputRequest,
        expectedGeometry: HiddenDisplayGeometry?,
        submit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError> {
        val target = request.target
        val display = displays.resolveDisplayForInput(
            target.owner, target.expectedGeneration, target.virtualOnly, expectedGeometry,
        ).getOrElse { return Result.Failure(it) }
        dispatchTextSubmission(request, display, submit).handleFailure { return Result.Failure(it) }
        return if (!display.isVirtual) Result.Success(Unit) else verifyOwnership(target)
    }

    private suspend fun dispatchTextSubmission(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        submit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError> =
        if (display.isVirtual && Build.VERSION.SDK_INT >= 35) {
            submitDirectVirtualInput(request, display, submit)
        } else {
            runWithImeSwitchAndRecovery(request, display, submit)
        }

    private suspend fun submitDirectVirtualInput(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        submit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError> {
        val focusedPackage = findTopPackageOnDisplay(display.displayId).getOrElse { return Result.Failure(it) }
        return submitToFocusedPackage(request, display, focusedPackage, afterSession = null, submit = submit)
    }

    private suspend fun runWithImeSwitchAndRecovery(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        submit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError> {
        val settings = inputMethod.readSettings(request.appPackage).getOrElse { return Result.Failure(it) }
        var recoveryPrepared = true
        var restored: Result<Unit, DeviceError> = Result.Success(Unit)
        val result = try {
            val prepared = inputProvider.prepareRecovery(request.appPackage, settings.previousInputMethod, settings.enabledInputMethods)
            recoveryPrepared = prepared is Result.Success
            prepared.flatMap { switchImeAndSubmit(request, display, settings.currentInputMethod, submit) }
        } finally {
            if (recoveryPrepared) restored = restoreImeAndClearRecovery(request.appPackage, settings)
        }
        return result.flatMap { restored }
    }

    private suspend fun switchImeAndSubmit(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        currentInputMethod: String,
        submit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError> {
        val focusedPackage = findTopPackageOnDisplay(display.displayId).getOrElse { return Result.Failure(it) }
        val previousSession = readInputGenerationBeforeSwitch(request.appPackage, currentInputMethod)
            .getOrElse { return Result.Failure(it) }
        inputMethod.activate(request.appPackage, currentInputMethod).handleFailure { return Result.Failure(it) }
        return submitToFocusedPackage(request, display, focusedPackage, previousSession, submit)
    }

    private suspend fun submitToFocusedPackage(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        focusedPackage: String,
        afterSession: Long?,
        submit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError> {
        val session = ActiveInputSession(display.displayId, focusedPackage, afterSession)
        ensureVirtualInputFocus(request, display, session).handleFailure { return Result.Failure(it) }
        return pollAndSubmitInput(request, session, submit)
    }

    private suspend fun restoreImeAndClearRecovery(
        appPackage: String,
        settings: InputMethodSettings,
    ): Result<Unit, DeviceError> = try {
        withContext(NonCancellable) {
            inputMethod.restore(appPackage, settings.previousInputMethod, settings.enabledInputMethods)
                .handleFailure { return@withContext Result.Failure(it) }
            inputProvider.clearRecovery(appPackage)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        log { error.message ?: "Failed to restore input method." }
        Result.Failure(DeviceError("adb_failed", error.message ?: "Failed to restore input method."))
    }

    private suspend fun findTopPackageOnDisplay(displayId: Int): Result<String, DeviceError> {
        val running = tasks.listRunningTasks().getOrElse { return Result.Failure(it) }
        return topPackageResult(running, displayId)
    }

    private fun topPackageResult(running: List<RunningTaskSummary>, displayId: Int): Result<String, DeviceError> {
        val packageName = findTopPackageName(running, displayId)
            ?: return Result.Failure(DeviceError("not_found", "not_found"))
        return Result.Success(packageName)
    }

    private fun findTopPackageName(running: List<RunningTaskSummary>, displayId: Int): String? =
        running.firstNotNullOfOrNull { topPackageOnDisplay(it, displayId) }

    private fun topPackageOnDisplay(task: RunningTaskSummary, displayId: Int): String? =
        if (task.displayId == displayId) task.topActivity?.packageName else null

    private suspend fun readInputGenerationBeforeSwitch(
        appPackage: String,
        currentInputMethod: String,
    ): Result<Long?, DeviceError> =
        if (inputMethod.isBotInputMethod(appPackage, currentInputMethod)) Result.Success(null)
        else inputProvider.readInputSessionGeneration(appPackage)

    private suspend fun ensureVirtualInputFocus(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        session: ActiveInputSession,
    ): Result<Unit, DeviceError> {
        if (!display.isVirtual) return Result.Success(Unit)
        verifyOwnership(request.target).handleFailure { return Result.Failure(it) }
        if (!needsFocusRenewal(queryRawInputSession(request, session), session.afterSession)) return Result.Success(Unit)
        return renewVirtualFocus(request.target, session)
    }

    private suspend fun renewVirtualFocus(
        target: OwnershipTarget,
        session: ActiveInputSession,
    ): Result<Unit, DeviceError> {
        verifyOwnership(target).handleFailure { return Result.Failure(it) }
        raceFocusRenewalWithTakeover(target, session).handleFailure { return Result.Failure(it) }
        return verifyOwnership(target)
    }

    private suspend fun raceFocusRenewalWithTakeover(
        target: OwnershipTarget,
        session: ActiveInputSession,
    ): Result<Unit, DeviceError> = coroutineScope {
        val result = AtomicReference<Result<Unit, DeviceError>?>(null)
        val takenOver = AtomicBoolean(false)
        val focusJob = launch(start = CoroutineStart.LAZY) {
            result.set(focus.renewDisplayFocus(session.displayId, session.focusedPackage))
        }
        val takeoverJob = launch(start = CoroutineStart.UNDISPATCHED) {
            displays.takeovers.first { it.owner == target.owner }
            takenOver.set(true)
            focusJob.cancel()
        }
        focusJob.start()
        focusJob.join()
        takeoverJob.cancel()
        when {
            takenOver.get() -> Result.Failure(DeviceError("user_takeover", "user_takeover"))
            else -> result.get() ?: Result.Failure(DeviceError("focus_unavailable", "focus_unavailable"))
        }
    }

    private suspend fun verifyOwnership(target: OwnershipTarget): Result<Unit, DeviceError> =
        displays.verifyDisplayOwnership(target.owner, target.expectedGeneration, target.virtualOnly)

    private fun needsFocusRenewal(before: Result<Long?, DeviceError>, previousSession: Long?): Boolean {
        val sessionId = (before as? Result.Success)?.value ?: return true
        return !isSessionAfter(sessionId, previousSession)
    }

    private fun isSessionAfter(sessionId: Long, afterSession: Long?): Boolean =
        if (afterSession != null) sessionId > afterSession else sessionId >= 0L

    private suspend fun pollAndSubmitInput(
        request: TextInputRequest,
        session: ActiveInputSession,
        submit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError> {
        while (SystemClock.uptimeMillis() < request.lease.inputDeadline) {
            currentCoroutineContext().ensureActive()
            val outcome = attemptSubmitOnce(request, session, submit)
            if (outcome != null) return outcome
            delay(50.milliseconds)
        }
        return Result.Failure(DeviceError("cancelled", "The input lease expired before the editor was ready."))
    }

    private suspend fun attemptSubmitOnce(
        request: TextInputRequest,
        session: ActiveInputSession,
        submit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError>? {
        val sessionId = queryReadyInputSession(request, session).getOrElse { return Result.Failure(it) } ?: return null
        if (!isSessionAfter(sessionId, session.afterSession)) return null
        return when (val submitted = submit(session, sessionId)) {
            is Result.Success -> if (submitted.value == InputSubmitResult.Performed) Result.Success(Unit) else null
            is Result.Failure -> submitted
        }
    }

    private suspend fun queryReadyInputSession(
        request: TextInputRequest,
        session: ActiveInputSession,
    ): Result<Long?, DeviceError> = when (val found = queryRawInputSession(request, session)) {
        is Result.Success -> found
        is Result.Failure -> mapSessionPollError(found)
    }

    private suspend fun queryRawInputSession(request: TextInputRequest, session: ActiveInputSession): Result<Long?, DeviceError> =
        inputProvider.querySession(
            request.appPackage,
            session.displayId,
            session.focusedPackage,
            request.lease.inputOwner,
            request.lease.inputLease,
            session.afterSession,
        )

    private fun mapSessionPollError(failure: Result.Failure<DeviceError>): Result<Long?, DeviceError> {
        if (failure.error.code in PENDING_INPUT_CODES) return Result.Success(null)
        return if (failure.error.code == "not_found") {
            Result.Failure(DeviceError("not_found", "Tap an editable input field before entering text"))
        } else {
            failure
        }
    }

    private companion object {
        val PENDING_INPUT_CODES = setOf("input_pending", "stale_input")
    }
}
