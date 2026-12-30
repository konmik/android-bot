package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.NonCancellable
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
    private val keyguard: AndroidKeyguard,
    private val dispatchers: AppDispatchers,
) {
    private class PhaseTracker {
        var current: UnlockPhase = UnlockPhase.Initialization
    }

    suspend fun unlock(
        kind: CredentialKind,
        secret: CharArray,
        timeoutMs: Long = 15_000L,
    ): Result<UnlockConfirmation, UnlockPhase> = withContext(dispatchers.io) {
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
    ): Result<UnlockConfirmation, UnlockPhase> = try {
        val outcome = unlockWithinSession(kind, secret, phase)
        confirmFinalUnlock(outcome)
    } finally {
        withContext(NonCancellable) { keyguard.close() }
    }

    private suspend fun confirmFinalUnlock(
        outcome: Result<UnlockConfirmation, UnlockPhase>,
    ): Result<UnlockConfirmation, UnlockPhase> {
        if (outcome is Result.Failure) return outcome
        return verifyStillUnlocked(outcome)
    }

    private suspend fun verifyStillUnlocked(
        outcome: Result<UnlockConfirmation, UnlockPhase>,
    ): Result<UnlockConfirmation, UnlockPhase> {
        val unlocked = keyguard.isUnlocked().getOrElse { return Result.Failure(UnlockPhase.Confirm) }
        return if (unlocked) outcome else Result.Failure(UnlockPhase.Confirm)
    }

    private suspend fun unlockWithinSession(
        kind: CredentialKind,
        secret: CharArray,
        phase: PhaseTracker,
    ): Result<UnlockConfirmation, UnlockPhase> {
        val initial = verifyForegroundOrAlreadyUnlocked(phase)
        if (initial != null) return initial
        val woken = wakeAndCheckUnlocked(phase)
        if (woken != null) return woken
        return dismissOrEnterCredential(kind, secret, phase)
    }

    private suspend fun verifyForegroundOrAlreadyUnlocked(phase: PhaseTracker): Result<UnlockConfirmation, UnlockPhase>? {
        val foreground = keyguard.isUserForeground().getOrElse { return Result.Failure(phase.current) }
        if (!foreground) return Result.Failure(phase.current)
        val unlocked = keyguard.isUnlocked().getOrElse { return Result.Failure(phase.current) }
        return if (unlocked) Result.Success(UnlockConfirmation.AlreadyUnlocked) else null
    }

    private suspend fun wakeAndCheckUnlocked(phase: PhaseTracker): Result<UnlockConfirmation, UnlockPhase>? {
        phase.current = UnlockPhase.Wake
        ensureAwake(phase).handleFailure { return Result.Failure(it) }
        val unlocked = keyguard.isUnlocked().getOrElse { return Result.Failure(phase.current) }
        return if (unlocked) Result.Success(UnlockConfirmation.Dismissed) else null
    }

    private suspend fun ensureAwake(phase: PhaseTracker): Result<Unit, UnlockPhase> {
        val awake = keyguard.isAwake().getOrElse { return Result.Failure(phase.current) }
        if (awake) return Result.Success(Unit)
        val woke = keyguard.wake().getOrElse { return Result.Failure(phase.current) }
        if (!woke) return Result.Failure(phase.current)
        return awaitCondition(phase, keyguard::isAwake)
    }

    private suspend fun dismissOrEnterCredential(
        kind: CredentialKind,
        secret: CharArray,
        phase: PhaseTracker,
    ): Result<UnlockConfirmation, UnlockPhase> {
        phase.current = UnlockPhase.Dismiss
        val dismissed = keyguard.dismiss().getOrElse { return Result.Failure(phase.current) }
        if (!dismissed) return Result.Failure(phase.current)
        return continueAfterDismiss(kind, secret, phase)
    }

    private suspend fun continueAfterDismiss(
        kind: CredentialKind,
        secret: CharArray,
        phase: PhaseTracker,
    ): Result<UnlockConfirmation, UnlockPhase> {
        val secure = resolveDeviceSecurity(kind, phase).getOrElse { return Result.Failure(it) }
        return if (secure) unlockWithCredential(kind, secret, phase) else awaitDismissedUnlock(phase)
    }

    private suspend fun resolveDeviceSecurity(
        kind: CredentialKind,
        phase: PhaseTracker,
    ): Result<Boolean, UnlockPhase> {
        if (kind == CredentialKind.None) return Result.Success(false)
        val secure = keyguard.isDeviceSecure().getOrElse { return Result.Failure(phase.current) }
        return Result.Success(secure)
    }

    private suspend fun awaitDismissedUnlock(phase: PhaseTracker): Result<UnlockConfirmation, UnlockPhase> {
        phase.current = UnlockPhase.Confirm
        awaitCondition(phase, keyguard::isUnlocked).handleFailure { return Result.Failure(it) }
        return Result.Success(UnlockConfirmation.Dismissed)
    }

    private suspend fun unlockWithCredential(
        kind: CredentialKind,
        secret: CharArray,
        phase: PhaseTracker,
    ): Result<UnlockConfirmation, UnlockPhase> {
        prepareCredentialControls(kind, phase).handleFailure { return Result.Failure(it) }
        val manualBefore = needsManualSubmit(kind, phase).getOrElse { return Result.Failure(it) }
        enterCredential(kind, secret, phase).handleFailure { return Result.Failure(it) }
        val manualSubmit = shouldSubmitCredential(kind, manualBefore, phase).getOrElse { return Result.Failure(it) }
        submitCredentialIfNeeded(kind, manualSubmit, phase).handleFailure { return Result.Failure(it) }
        phase.current = UnlockPhase.Confirm
        awaitCondition(phase, keyguard::isUnlocked).handleFailure { return Result.Failure(it) }
        return Result.Success(UnlockConfirmation.CredentialAccepted)
    }

    private suspend fun shouldSubmitCredential(
        kind: CredentialKind,
        hadSubmitBeforeInput: Boolean,
        phase: PhaseTracker,
    ): Result<Boolean, UnlockPhase> =
        if (hadSubmitBeforeInput) Result.Success(true) else needsManualSubmit(kind, phase)

    private suspend fun prepareCredentialControls(kind: CredentialKind, phase: PhaseTracker): Result<Unit, UnlockPhase> {
        phase.current = UnlockPhase.Connect
        val connected = keyguard.connect().getOrElse { return Result.Failure(phase.current) }
        if (!connected) return Result.Failure(phase.current)
        return awaitAndFocusControls(kind, phase)
    }

    private suspend fun awaitAndFocusControls(kind: CredentialKind, phase: PhaseTracker): Result<Unit, UnlockPhase> {
        phase.current = UnlockPhase.Controls
        awaitCondition(phase) { keyguard.hasControls(kind) }.handleFailure { return Result.Failure(it) }
        phase.current = UnlockPhase.Focus
        return focusIfPassword(kind, phase)
    }

    private suspend fun focusIfPassword(kind: CredentialKind, phase: PhaseTracker): Result<Unit, UnlockPhase> {
        if (kind != CredentialKind.Password) return Result.Success(Unit)
        val focused = keyguard.focusPassword().getOrElse { return Result.Failure(phase.current) }
        if (!focused) return Result.Failure(phase.current)
        return awaitCondition(phase, keyguard::isPasswordFocused)
    }

    private suspend fun needsManualSubmit(kind: CredentialKind, phase: PhaseTracker): Result<Boolean, UnlockPhase> {
        if (kind == CredentialKind.Password) return Result.Success(true)
        val hasSubmit = keyguard.hasPinSubmit().getOrElse { return Result.Failure(phase.current) }
        return Result.Success(hasSubmit)
    }

    private suspend fun enterCredential(
        kind: CredentialKind,
        secret: CharArray,
        phase: PhaseTracker,
    ): Result<Unit, UnlockPhase> {
        phase.current = UnlockPhase.Input
        return when (kind) {
            CredentialKind.Pin -> enterPinDigits(secret, phase)
            CredentialKind.Password -> enterPassword(secret, phase)
            CredentialKind.None -> Result.Failure(phase.current)
        }
    }

    private suspend fun enterPassword(secret: CharArray, phase: PhaseTracker): Result<Unit, UnlockPhase> {
        val applied = keyguard.setPassword(secret).getOrElse { return Result.Failure(phase.current) }
        return if (applied) Result.Success(Unit) else Result.Failure(phase.current)
    }

    private suspend fun enterPinDigits(secret: CharArray, phase: PhaseTracker): Result<Unit, UnlockPhase> {
        for (digit in secret) {
            val pressed = keyguard.pressDigit(digit).getOrElse { return Result.Failure(phase.current) }
            if (!pressed) return Result.Failure(phase.current)
        }
        return Result.Success(Unit)
    }

    private suspend fun submitCredentialIfNeeded(
        kind: CredentialKind,
        manualSubmit: Boolean,
        phase: PhaseTracker,
    ): Result<Unit, UnlockPhase> {
        if (!manualSubmit) return Result.Success(Unit)
        phase.current = UnlockPhase.Submit
        val submitted = keyguard.submit(kind).getOrElse { return Result.Failure(phase.current) }
        return if (submitted) Result.Success(Unit) else Result.Failure(phase.current)
    }

    private suspend fun awaitCondition(
        phase: PhaseTracker,
        isReady: suspend () -> Result<Boolean, DeviceError>,
    ): Result<Unit, UnlockPhase> {
        while (true) {
            currentCoroutineContext().ensureActive()
            val ok = isReady().getOrElse { return Result.Failure(phase.current) }
            if (ok) return Result.Success(Unit)
            delay(50.milliseconds)
        }
    }
}
