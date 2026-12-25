package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.handleFailure
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

enum class UnlockPhase(val wireName: String) {
    Initialization("initialization"),
    Wake("wake-display"),
    Dismiss("dismiss-keyguard"),
    Connect("connect"),
    Controls("lock-controls"),
    Focus("focus"),
    Input("credential-input"),
    Submit("submit"),
    Confirm("confirm"),
}

enum class UnlockConfirmation { AlreadyUnlocked, Dismissed, CredentialAccepted }

class ScreenUnlock(
    private val screen: AndroidKeyguard,
    private val ioDispatcher: CoroutineDispatcher,
    private val timeoutMs: Long = 15_000L,
) {
    private suspend fun await(ready: suspend () -> Boolean): Boolean {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (ready()) return true
            delay(50.milliseconds)
        }
    }

    private class PhaseTracker {
        var current: UnlockPhase = UnlockPhase.Initialization
    }

    suspend fun unlock(kind: CredentialKind, secret: CharArray): Result<UnlockConfirmation, UnlockPhase> = withContext(ioDispatcher) {
        val phase = PhaseTracker()
        try {
            withTimeout(timeoutMs.milliseconds) {
                runUnlockFlow(kind, secret, phase)
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.Failure(phase.current)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.Failure(phase.current)
        } catch (_: LinkageError) {
            Result.Failure(phase.current)
        }
    }

    private suspend fun runUnlockFlow(
        kind: CredentialKind,
        secret: CharArray,
        phase: PhaseTracker,
    ): Result<UnlockConfirmation, UnlockPhase> {
        val outcome = screen.use { unlockWithinSession(kind, secret, phase) }
        return confirmFinalUnlock(outcome)
    }

    private suspend fun confirmFinalUnlock(
        outcome: Result<UnlockConfirmation, UnlockPhase>,
    ): Result<UnlockConfirmation, UnlockPhase> {
        if (outcome is Result.Failure) return outcome
        return verifyStillUnlocked(outcome)
    }

    private suspend fun verifyStillUnlocked(
        outcome: Result<UnlockConfirmation, UnlockPhase>,
    ): Result<UnlockConfirmation, UnlockPhase> =
        if (screen.isUnlocked()) outcome else Result.Failure(UnlockPhase.Confirm)

    private suspend fun unlockWithinSession(
        kind: CredentialKind,
        secret: CharArray,
        phase: PhaseTracker,
    ): Result<UnlockConfirmation, UnlockPhase> {
        val initial = checkInitialState(phase)
        if (initial != null) return initial
        val woken = wakeAndCheckUnlocked(phase)
        if (woken != null) return woken
        return dismissOrEnterCredential(kind, secret, phase)
    }

    private suspend fun checkInitialState(phase: PhaseTracker): Result<UnlockConfirmation, UnlockPhase>? {
        if (!screen.isUserForeground()) return Result.Failure(phase.current)
        if (screen.isUnlocked()) return Result.Success(UnlockConfirmation.AlreadyUnlocked)
        return null
    }

    private suspend fun wakeAndCheckUnlocked(phase: PhaseTracker): Result<UnlockConfirmation, UnlockPhase>? {
        phase.current = UnlockPhase.Wake
        if (!ensureAwake()) return Result.Failure(phase.current)
        if (screen.isUnlocked()) return Result.Success(UnlockConfirmation.Dismissed)
        return null
    }

    private suspend fun ensureAwake(): Boolean {
        if (screen.isAwake()) return true
        return screen.wake() && await(screen::isAwake)
    }

    private suspend fun dismissOrEnterCredential(
        kind: CredentialKind,
        secret: CharArray,
        phase: PhaseTracker,
    ): Result<UnlockConfirmation, UnlockPhase> {
        phase.current = UnlockPhase.Dismiss
        if (!screen.dismiss()) return Result.Failure(phase.current)
        if (kind == CredentialKind.None || !screen.isDeviceSecure()) {
            return confirmDismissed(phase)
        }
        return unlockWithCredential(kind, secret, phase)
    }

    private suspend fun confirmDismissed(phase: PhaseTracker): Result<UnlockConfirmation, UnlockPhase> {
        phase.current = UnlockPhase.Confirm
        await(screen::isUnlocked)
        return Result.Success(UnlockConfirmation.Dismissed)
    }

    private suspend fun unlockWithCredential(
        kind: CredentialKind,
        secret: CharArray,
        phase: PhaseTracker,
    ): Result<UnlockConfirmation, UnlockPhase> {
        prepareCredentialControls(kind, phase).handleFailure { return Result.Failure(it) }
        val manualSubmitBeforeInput = needsManualSubmit(kind)
        enterCredential(kind, secret, phase).handleFailure { return Result.Failure(it) }
        val manualSubmit = shouldSubmitCredential(kind, manualSubmitBeforeInput)
        submitCredentialIfNeeded(kind, manualSubmit, phase).handleFailure { return Result.Failure(it) }
        phase.current = UnlockPhase.Confirm
        await(screen::isUnlocked)
        return Result.Success(UnlockConfirmation.CredentialAccepted)
    }

    private suspend fun shouldSubmitCredential(kind: CredentialKind, hadSubmitBeforeInput: Boolean): Boolean =
        if (hadSubmitBeforeInput) true else needsManualSubmit(kind)

    private suspend fun prepareCredentialControls(kind: CredentialKind, phase: PhaseTracker): Result<Unit, UnlockPhase> {
        phase.current = UnlockPhase.Connect
        if (!screen.connect()) return Result.Failure(phase.current)
        return awaitAndFocusControls(kind, phase)
    }

    private suspend fun awaitAndFocusControls(kind: CredentialKind, phase: PhaseTracker): Result<Unit, UnlockPhase> {
        phase.current = UnlockPhase.Controls
        await { screen.hasControls(kind) }
        phase.current = UnlockPhase.Focus
        return if (focusIfPassword(kind)) Result.Success(Unit) else Result.Failure(phase.current)
    }

    private suspend fun focusIfPassword(kind: CredentialKind): Boolean {
        if (kind != CredentialKind.Password) return true
        return focusPasswordField()
    }

    private suspend fun focusPasswordField(): Boolean =
        if (screen.focusPassword()) await(screen::passwordFocused) else false

    private suspend fun needsManualSubmit(kind: CredentialKind): Boolean =
        kind == CredentialKind.Password || screen.hasPinSubmit()

    private suspend fun enterCredential(kind: CredentialKind, secret: CharArray, phase: PhaseTracker): Result<Unit, UnlockPhase> {
        phase.current = UnlockPhase.Input
        return if (enterCredentialValue(kind, secret)) Result.Success(Unit) else Result.Failure(phase.current)
    }

    private suspend fun enterCredentialValue(kind: CredentialKind, secret: CharArray): Boolean =
        if (kind == CredentialKind.Pin) enterPinDigits(secret) else enterPasswordIfSelected(kind, secret)

    private suspend fun enterPasswordIfSelected(kind: CredentialKind, secret: CharArray): Boolean =
        if (kind == CredentialKind.Password) screen.setPassword(secret) else false

    private suspend fun enterPinDigits(secret: CharArray): Boolean {
        var ok = true
        for (digit in secret) {
            ok = pressDigitIfOk(ok, digit)
        }
        return ok
    }

    private suspend fun pressDigitIfOk(ok: Boolean, digit: Char): Boolean =
        if (ok) screen.pressDigit(digit) else false

    private suspend fun submitCredentialIfNeeded(
        kind: CredentialKind,
        manualSubmit: Boolean,
        phase: PhaseTracker,
    ): Result<Unit, UnlockPhase> {
        if (!manualSubmit) return Result.Success(Unit)
        return submitCredential(kind, phase)
    }

    private suspend fun submitCredential(kind: CredentialKind, phase: PhaseTracker): Result<Unit, UnlockPhase> {
        phase.current = UnlockPhase.Submit
        return if (screen.submit(kind)) Result.Success(Unit) else Result.Failure(phase.current)
    }
}
