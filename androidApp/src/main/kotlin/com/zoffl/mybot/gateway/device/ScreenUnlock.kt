package com.zoffl.mybot.gateway.device

import android.os.SystemClock
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.util.Result
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runInterruptible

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

class UnlockDeadline(private val cancelled: AtomicBoolean) {
    private val deadline = SystemClock.elapsedRealtime() + 15_000

    fun active(): Boolean = !cancelled.get() && !Thread.currentThread().isInterrupted &&
        SystemClock.elapsedRealtime() < deadline

    fun pause() = Thread.sleep(50)
}

class ScreenUnlock(
    private val screen: AndroidKeyguard,
    private val time: UnlockDeadline,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private fun await(ready: () -> Boolean): Boolean {
        while (time.active()) {
            if (ready()) return time.active()
            time.pause()
        }
        return false
    }

    suspend fun unlock(kind: CredentialKind, secret: CharArray): Result<UnlockConfirmation, UnlockPhase> =
        runInterruptible(ioDispatcher) { attempt(kind, secret) }

    private fun attempt(kind: CredentialKind, secret: CharArray): Result<UnlockConfirmation, UnlockPhase> {
        var phase = UnlockPhase.Initialization
        try {
            val result = screen.use {
                if (!time.active() || !screen.currentUser()) return Result.Failure(phase)
                if (screen.unlocked()) return@use UnlockConfirmation.AlreadyUnlocked

                phase = UnlockPhase.Wake
                if (!screen.awake() && (!screen.wake() || !await(screen::awake))) return Result.Failure(phase)
                if (screen.unlocked()) return@use UnlockConfirmation.Dismissed

                phase = UnlockPhase.Dismiss
                if (!time.active() || !screen.dismiss()) return Result.Failure(phase)
                if (kind == CredentialKind.None || !screen.secure()) {
                    phase = UnlockPhase.Confirm
                    if (!await(screen::unlocked)) return Result.Failure(phase)
                    return@use UnlockConfirmation.Dismissed
                }

                phase = UnlockPhase.Connect
                if (!time.active()) return Result.Failure(phase)
                if (!screen.connect()) return Result.Failure(phase)
                phase = UnlockPhase.Controls
                if (!await { screen.hasControls(kind) }) return Result.Failure(phase)
                phase = UnlockPhase.Focus
                if (kind == CredentialKind.Password && (!screen.focusPassword() || !await(screen::passwordFocused))) {
                    return Result.Failure(phase)
                }
                val manualSubmit = kind == CredentialKind.Password || screen.hasPinSubmit()

                phase = UnlockPhase.Input
                when (kind) {
                    CredentialKind.Pin -> for (digit in secret) {
                        if (!time.active() || !screen.pressDigit(digit)) return Result.Failure(phase)
                    }
                    CredentialKind.Password -> if (!time.active() || !screen.setPassword(secret)) return Result.Failure(phase)
                    CredentialKind.None -> return Result.Failure(phase)
                }
                if (manualSubmit) {
                    phase = UnlockPhase.Submit
                    if (!time.active() || !screen.submit(kind)) return Result.Failure(phase)
                }
                phase = UnlockPhase.Confirm
                if (!await(screen::unlocked)) return Result.Failure(phase)
                UnlockConfirmation.CredentialAccepted
            }
            return if (time.active() && screen.unlocked()) Result.Success(result) else Result.Failure(UnlockPhase.Confirm)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Result.Failure(phase)
        } catch (_: Exception) {
            return Result.Failure(phase)
        } catch (_: LinkageError) {
            return Result.Failure(phase)
        }
    }
}
