package com.zoffl.android.bot.handler.device

import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenInputLease
import com.zoffl.android.bot.gateway.device.HiddenInputMethodGateway
import com.zoffl.android.bot.gateway.device.HiddenInputProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenOwnerDisplay
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.HiddenVirtualDisplayGateway
import com.zoffl.android.bot.gateway.device.HiddenVirtualTextInputGateway
import com.zoffl.android.bot.gateway.device.InputMethodSettings
import com.zoffl.android.bot.gateway.device.InputSubmitResult
import com.zoffl.android.bot.gateway.device.RunningTaskSummary
import com.zoffl.android.bot.gateway.device.VirtualKeyStep
import com.zoffl.android.bot.gateway.device.VirtualTextActionOutcome
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.stateful.device.HiddenDisplaySessionState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class HiddenTextInputHandler(
    private val tasks: HiddenTasks,
    private val displays: HiddenDisplaySession,
    private val displayGateway: HiddenVirtualDisplayGateway,
    private val inputMethod: HiddenInputMethodGateway,
    private val inputProvider: HiddenInputProviderGateway,
    private val virtualInput: HiddenVirtualTextInputGateway,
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

    private enum class AbortReason {
        Takeover,
        SessionLost,
    }

    private val imeMutex = Mutex()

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
        return executeGuardedTextInput(
            request = request,
            expectedGeometry = expectedGeometry,
            virtualAction = { displayId -> performVirtualTypeText(displayId, lease.inputDeadline, text) },
            physicalSubmit = { session, sessionId ->
                inputProvider.typeText(
                    request.appPackage, session.displayId, session.focusedPackage,
                    request.lease.inputOwner, request.lease.inputLease, session.afterSession, sessionId, text,
                )
            },
        )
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
        return executeGuardedTextInput(
            request = request,
            expectedGeometry = expectedGeometry,
            virtualAction = { displayId -> performVirtualEditorAction(displayId, lease.inputDeadline) },
            physicalSubmit = { session, sessionId ->
                inputProvider.performEditorAction(
                    request.appPackage, session.displayId, session.focusedPackage,
                    request.lease.inputOwner, request.lease.inputLease, session.afterSession, sessionId,
                )
            },
        )
    }

    suspend fun recoverInputMethod(appPackage: String): Result<Unit, DeviceError> = imeMutex.withLock {
        val saved = inputProvider.readRecovery(appPackage).getOrElse { return@withLock Result.Failure(it) }
            ?: return@withLock Result.Success(Unit)
        if (saved.previousInputMethod.isNotEmpty()) {
            inputMethod.restore(appPackage, saved.previousInputMethod, saved.enabledInputMethods)
                .handleFailure { return@withLock Result.Failure(it) }
        }
        inputProvider.clearRecovery(appPackage)
    }

    private suspend fun executeGuardedTextInput(
        request: TextInputRequest,
        expectedGeometry: HiddenDisplayGeometry?,
        virtualAction: suspend (Int) -> Result<Unit, DeviceError>,
        physicalSubmit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError> {
        val target = request.target
        val display = displays.resolveDisplayForInput(
            target.owner, target.expectedGeneration, target.virtualOnly, expectedGeometry,
        ).getOrElse { return Result.Failure(it) }
        if (display.isVirtual) return executeVirtualTextInput(target, display.displayId, virtualAction)
        return runWithImeSwitchAndRecovery(request, display, physicalSubmit)
    }

    private suspend fun performVirtualTypeText(displayId: Int, deadlineMs: Long, text: String): Result<Unit, DeviceError> {
        val outcome = virtualInput.trySetText(displayId, deadlineMs, text).getOrElse { return Result.Failure(it) }
        return finishVirtualTextOutcome(displayId, outcome, text)
    }

    private suspend fun finishVirtualTextOutcome(
        displayId: Int,
        outcome: VirtualTextActionOutcome,
        text: String,
    ): Result<Unit, DeviceError> = when (outcome) {
        VirtualTextActionOutcome.Performed -> Result.Success(Unit)
        VirtualTextActionOutcome.NotFound -> missingEditableFieldError()
        VirtualTextActionOutcome.Rejected -> sendFallbackTextKeys(displayId, text)
    }

    private suspend fun sendFallbackTextKeys(displayId: Int, text: String): Result<Unit, DeviceError> {
        val steps = buildVirtualTextReplacementSteps(text).getOrElse { return Result.Failure(it) }
        return displayGateway.sendVirtualKeyEvents(displayId, steps)
    }

    private suspend fun performVirtualEditorAction(displayId: Int, deadlineMs: Long): Result<Unit, DeviceError> {
        val outcome = virtualInput.tryEditorAction(displayId, deadlineMs).getOrElse { return Result.Failure(it) }
        return when (outcome) {
            VirtualTextActionOutcome.Performed -> Result.Success(Unit)
            VirtualTextActionOutcome.NotFound -> missingEditableFieldError()
            VirtualTextActionOutcome.Rejected -> displayGateway.sendVirtualKeyEvents(displayId, enterKeySteps())
        }
    }

    private suspend fun executeVirtualTextInput(
        target: OwnershipTarget,
        displayId: Int,
        virtualAction: suspend (Int) -> Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> {
        raceVirtualInputWithLifecycle(target, displayId) {
            verifyOwnership(target).handleFailure { return@raceVirtualInputWithLifecycle Result.Failure(it) }
            virtualAction(displayId)
        }.handleFailure { return Result.Failure(it) }
        return verifyOwnership(target)
    }

    private suspend fun raceVirtualInputWithLifecycle(
        target: OwnershipTarget,
        displayId: Int,
        block: suspend () -> Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> = coroutineScope {
        val result = AtomicReference<Result<Unit, DeviceError>?>(null)
        val abortReason = AtomicReference<AbortReason?>(null)
        val inputJob = launch(start = CoroutineStart.LAZY) {
            result.set(block())
        }
        val takeoverJob = launch(start = CoroutineStart.UNDISPATCHED) {
            displays.takeovers.first { matchesTakeover(it, target) }
            if (abortReason.compareAndSet(null, AbortReason.Takeover)) inputJob.cancel()
        }
        val closeJob = launch(start = CoroutineStart.UNDISPATCHED) {
            displays.state.first { isDisplaySessionLost(it, target, displayId) }
            if (abortReason.compareAndSet(null, AbortReason.SessionLost)) inputJob.cancel()
        }
        inputJob.start()
        inputJob.join()
        takeoverJob.cancel()
        closeJob.cancel()
        resolveVirtualRaceOutcome(abortReason.get(), result.get(), inputJob.isCancelled)
    }

    private suspend fun resolveVirtualRaceOutcome(
        abortReason: AbortReason?,
        result: Result<Unit, DeviceError>?,
        inputCancelled: Boolean,
    ): Result<Unit, DeviceError> {
        abortErrorFor(abortReason)?.let { return Result.Failure(it) }
        return result ?: resolveMissingVirtualResult(inputCancelled)
    }

    private fun abortErrorFor(reason: AbortReason?): DeviceError? = when (reason) {
        AbortReason.Takeover -> DeviceError("user_takeover", "user_takeover")
        AbortReason.SessionLost -> DeviceError("hidden_target_required", "The hidden target changed. Launch the app again.")
        null -> null
    }

    private suspend fun resolveMissingVirtualResult(inputCancelled: Boolean): Result<Unit, DeviceError> {
        if (!inputCancelled) return Result.Failure(DeviceError("adb_failed", "Virtual text input did not complete."))
        currentCoroutineContext().ensureActive()
        throw CancellationException("Virtual text input cancelled.")
    }

    private fun matchesTakeover(event: HiddenTakeoverEvent, target: OwnershipTarget): Boolean =
        (event.owner == target.owner) and matchesGeneration(event.generation, target.expectedGeneration)

    private fun isDisplaySessionLost(
        state: HiddenDisplaySessionState,
        target: OwnershipTarget,
        displayId: Int,
    ): Boolean = state.closed or isOwnershipMismatch(state, target, displayId)

    private fun isOwnershipMismatch(
        state: HiddenDisplaySessionState,
        target: OwnershipTarget,
        displayId: Int,
    ): Boolean = !matchesOwnerAndDisplay(state, target, displayId) || !matchesGeneration(state.generation, target.expectedGeneration)

    private fun matchesOwnerAndDisplay(
        state: HiddenDisplaySessionState,
        target: OwnershipTarget,
        displayId: Int,
    ): Boolean = state.owner == target.owner && state.displayId == displayId

    private fun matchesGeneration(actual: Long, expected: Long?): Boolean =
        expected == null || actual == expected

    private suspend fun runWithImeSwitchAndRecovery(
        request: TextInputRequest,
        display: HiddenOwnerDisplay,
        submit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError> = imeMutex.withLock {
        val settings = inputMethod.readSettings(request.appPackage).getOrElse { return@withLock Result.Failure(it) }
        var recoveryPrepared = true
        var restored: Result<Unit, DeviceError> = Result.Success(Unit)
        val result = try {
            val prepared = inputProvider.prepareRecovery(request.appPackage, settings.previousInputMethod, settings.enabledInputMethods)
            recoveryPrepared = prepared is Result.Success
            prepared.flatMap { switchImeAndSubmit(request, display, settings.currentInputMethod, submit) }
        } finally {
            if (recoveryPrepared) restored = restoreImeAndClearRecovery(request.appPackage, settings)
        }
        currentCoroutineContext().ensureActive()
        result.flatMap { restored }.flatMap { verifyOwnership(request.target) }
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
        return pollAndSubmitInput(request, ActiveInputSession(display.displayId, focusedPackage, previousSession), submit)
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
        currentCoroutineContext().ensureActive()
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

    private suspend fun verifyOwnership(target: OwnershipTarget): Result<Unit, DeviceError> =
        displays.verifyDisplayOwnership(target.owner, target.expectedGeneration, target.virtualOnly)

    private fun isSessionAfter(sessionId: Long, afterSession: Long?): Boolean =
        if (afterSession != null) sessionId > afterSession else sessionId >= 0L

    private suspend fun pollAndSubmitInput(
        request: TextInputRequest,
        session: ActiveInputSession,
        submit: suspend (ActiveInputSession, Long) -> Result<InputSubmitResult, DeviceError>,
    ): Result<Unit, DeviceError> {
        while (SystemClock.uptimeMillis() < request.lease.inputDeadline) {
            currentCoroutineContext().ensureActive()
            verifyOwnership(request.target).handleFailure { return Result.Failure(it) }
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
        return if (failure.error.code == "not_found") missingEditableFieldError() else failure
    }

    private fun <T> missingEditableFieldError(): Result<T, DeviceError> =
        Result.Failure(DeviceError("not_found", "Tap an editable input field before entering text"))

    private companion object {
        val PENDING_INPUT_CODES = setOf("input_pending", "stale_input")
    }
}

fun buildVirtualTextReplacementSteps(text: String): Result<List<VirtualKeyStep>, DeviceError> {
    val steps = clearSelectionKeySteps()
    if (text.isEmpty()) return Result.Success(steps)
    val typed = encodeTextKeySteps(text).getOrElse { return Result.Failure(it) }
    return Result.Success(steps + typed)
}

private fun clearSelectionKeySteps(): List<VirtualKeyStep> = listOf(
    VirtualKeyStep(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_DOWN),
    VirtualKeyStep(KeyEvent.KEYCODE_A, KeyEvent.ACTION_DOWN),
    VirtualKeyStep(KeyEvent.KEYCODE_A, KeyEvent.ACTION_UP),
    VirtualKeyStep(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_UP),
    VirtualKeyStep(KeyEvent.KEYCODE_DEL, KeyEvent.ACTION_DOWN),
    VirtualKeyStep(KeyEvent.KEYCODE_DEL, KeyEvent.ACTION_UP),
)

private fun enterKeySteps(): List<VirtualKeyStep> = listOf(
    VirtualKeyStep(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN),
    VirtualKeyStep(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP),
)

private fun encodeTextKeySteps(text: String): Result<List<VirtualKeyStep>, DeviceError> {
    val events = loadVirtualKeyEvents(text).getOrElse { return Result.Failure(it) }
    return mapKeyEventsToSteps(events)
}

private fun loadVirtualKeyEvents(text: String): Result<Array<KeyEvent>, DeviceError> {
    val loaded = captureResult({ keyMapUnavailableError(it) }) {
        KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
    }.getOrElse { return Result.Failure(it) }
    return if (loaded != null) Result.Success(loaded) else unsupportedFallbackCharactersError()
}

private fun keyMapUnavailableError(error: Throwable): DeviceError =
    DeviceError("action_failed", error.message ?: "Virtual keyboard character map is unavailable.")

private fun mapKeyEventsToSteps(events: Array<KeyEvent>): Result<List<VirtualKeyStep>, DeviceError> {
    val steps = ArrayList<VirtualKeyStep>(events.size)
    for (event in events) {
        val step = toVirtualKeyStep(event) ?: return unsupportedFallbackCharactersError()
        steps.add(step)
    }
    return Result.Success(steps)
}

private fun toVirtualKeyStep(event: KeyEvent): VirtualKeyStep? {
    val validAction = (event.action == KeyEvent.ACTION_DOWN) or (event.action == KeyEvent.ACTION_UP)
    if (!(validAction and (event.keyCode != KeyEvent.KEYCODE_UNKNOWN))) return null
    return VirtualKeyStep(event.keyCode, event.action)
}

private fun <T> unsupportedFallbackCharactersError(): Result<T, DeviceError> =
    Result.Failure(DeviceError("action_failed", "The focused field rejected text replacement and cannot accept these characters via hardware keyboard."))
