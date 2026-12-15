package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.util.Result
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

    suspend fun unlock(kind: CredentialKind, secret: CharArray): Result<UnlockConfirmation, UnlockPhase> = withContext(ioDispatcher) {
        var phase = UnlockPhase.Initialization
        try {
            withTimeout(timeoutMs.milliseconds) {
                val result = screen.use {
                    if (!screen.isUserForeground()) return@withTimeout Result.Failure(phase)
                    if (screen.isUnlocked()) return@use UnlockConfirmation.AlreadyUnlocked

                    phase = UnlockPhase.Wake
                    if (!screen.isAwake() && (!screen.wake() || !await(screen::isAwake))) return@withTimeout Result.Failure(phase)
                    if (screen.isUnlocked()) return@use UnlockConfirmation.Dismissed

                    phase = UnlockPhase.Dismiss
                    if (!screen.dismiss()) return@withTimeout Result.Failure(phase)
                    if (kind == CredentialKind.None || !screen.isDeviceSecure()) {
                        phase = UnlockPhase.Confirm
                        await(screen::isUnlocked)
                        return@use UnlockConfirmation.Dismissed
                    }

                    phase = UnlockPhase.Connect
                    if (!screen.connect()) return@withTimeout Result.Failure(phase)
                    phase = UnlockPhase.Controls
                    await { screen.hasControls(kind) }
                    phase = UnlockPhase.Focus
                    if (kind == CredentialKind.Password && (!screen.focusPassword() || !await(screen::passwordFocused))) {
                        return@withTimeout Result.Failure(phase)
                    }
                    val manualSubmit = kind == CredentialKind.Password || screen.hasPinSubmit()

                    phase = UnlockPhase.Input
                    when (kind) {
                        CredentialKind.Pin -> for (digit in secret) if (!screen.pressDigit(digit)) return@withTimeout Result.Failure(phase)
                        CredentialKind.Password -> if (!screen.setPassword(secret)) return@withTimeout Result.Failure(phase)
                        CredentialKind.None -> return@withTimeout Result.Failure(phase)
                    }
                    if (manualSubmit) {
                        phase = UnlockPhase.Submit
                        if (!screen.submit(kind)) return@withTimeout Result.Failure(phase)
                    }
                    phase = UnlockPhase.Confirm
                    await(screen::isUnlocked)
                    UnlockConfirmation.CredentialAccepted
                }
                if (screen.isUnlocked()) Result.Success(result) else Result.Failure(UnlockPhase.Confirm)
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.Failure(phase)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.Failure(phase)
        } catch (_: LinkageError) {
            Result.Failure(phase)
        }
    }
}
