package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.gateway.settings.ReserveCredentialFailure
import com.zoffl.mybot.gateway.settings.ReservedScreenCredential
import com.zoffl.mybot.gateway.settings.ScreenCredentialAttempt
import com.zoffl.mybot.gateway.settings.ScreenCredentialStore
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ScreenCredentials(
    private val store: ScreenCredentialStore,
    private val hiddenApps: HiddenApps,
    private val screen: ScreenStatus,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val operations = Mutex()
    private val stateful: Stateful<CredentialStatus> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = Readiness.Loading,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<CredentialStatus> = stateful.state

    suspend fun initialize() {
        if (state.value != Readiness.Loading) return
        currentCoroutineContext().ensureActive()
        val job = scope.launch {
            operations.withLock {
                if (state.value == Readiness.Loading) refreshLocked()
            }
        }
        job.join()
        if (job.isCancelled) throw CancellationException("Screen credentials initialization was cancelled.")
    }

    suspend fun save(kind: CredentialKind, secret: String): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        var result: Result<Unit, String> = Result.Failure("Could not save the screen credential.")
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            operations.withLock {
                val saved = captureResult("Could not save the screen credential.") {
                    store.save(kind, secret)
                }.flatMap { it }
                when (saved) {
                    is Result.Success -> stateful.update { Readiness.Ready(ScreenCredentialState(kind)) }
                    is Result.Failure -> refreshLocked()
                }
                result = saved
            }
        }
        job.join()
        if (job.isCancelled) throw CancellationException("Screen credential save was cancelled.")
        return result
    }

    suspend fun remove(): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        var result: Result<Unit, String> = Result.Failure("Could not remove the screen credential.")
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            operations.withLock {
                val removed = captureResult("Could not remove the screen credential.") {
                    store.delete()
                }.flatMap { it }
                when (removed) {
                    is Result.Success -> stateful.update { Readiness.NotSetUp }
                    is Result.Failure -> stateful.update { Readiness.Partial(CredentialAttention()) }
                }
                result = removed
            }
        }
        job.join()
        if (job.isCancelled) throw CancellationException("Screen credential removal was cancelled.")
        return result
    }

    suspend fun requireUnlocked(owner: String): Result<Unit, DeviceError> = operations.withLock {
        if (state.value == Readiness.Loading) refreshLocked()
        val alreadyUnlocked = checkAlreadyUnlocked().getOrElse { return@withLock Result.Failure(it) }
        if (alreadyUnlocked) Result.Success(Unit) else unlockLockedScreen(owner)
    }

    private suspend fun checkAlreadyUnlocked(): Result<Boolean, DeviceError> {
        val unlockedNow = screen.unlocked().getOrElse { return Result.Failure(unlockFailed()) }
        if (!unlockedNow) return Result.Success(false)
        return verifyArmedWhileUnlocked()
    }

    private suspend fun verifyArmedWhileUnlocked(): Result<Boolean, DeviceError> = when (val armed = store.requireArmed()) {
        is Result.Success -> {
            stateful.update { Readiness.Ready(ScreenCredentialState(armed.value)) }
            Result.Success(isScreenUnlocked())
        }
        is Result.Failure -> {
            applyReserveFailure(armed.error)
            Result.Failure(required())
        }
    }

    private suspend fun unlockLockedScreen(owner: String): Result<Unit, DeviceError> {
        val reserved = store.reserve().getOrElse { failure ->
            applyReserveFailure(failure)
            return Result.Failure(reserveFailureError(failure))
        }
        return performReservedUnlock(owner, reserved)
    }

    private fun reserveFailureError(failure: ReserveCredentialFailure): DeviceError =
        if (failure is ReserveCredentialFailure.WriteFailed) unlockFailed() else required()

    private suspend fun performReservedUnlock(owner: String, reserved: ReservedScreenCredential): Result<Unit, DeviceError> {
        var confirmed = false
        return try {
            hiddenApps.unlockScreen(owner, DisplayPolicy.PhysicalAllowed, reserved.kind, reserved.secret).handleFailure { error ->
                return Result.Failure(normalizeUnlockError(error))
            }
            if (!isScreenUnlocked()) return Result.Failure(unlockFailed())
            withContext(NonCancellable) {
                store.confirm(reserved).handleFailure { return@withContext Result.Failure(unlockFailed()) }
                stateful.update { Readiness.Ready(ScreenCredentialState(reserved.kind)) }
                confirmed = true
                Result.Success(Unit)
            }
        } finally {
            if (!confirmed) markCredentialAttention(reserved.kind)
        }
    }

    private suspend fun isScreenUnlocked(): Boolean = screen.unlocked().getOrElse { false }

    private fun normalizeUnlockError(error: DeviceError): DeviceError =
        if (error.code.startsWith("screen_unlock_")) error else unlockFailed()

    private suspend fun markCredentialAttention(kind: CredentialKind) {
        withContext(NonCancellable) {
            stateful.update { Readiness.Partial(CredentialAttention(kind)) }
        }
    }

    private suspend fun refreshLocked() {
        val read = captureResult("Could not read screen credential status.") {
            store.readStatus()
        }.flatMap { it }
        stateful.update {
            when (read) {
                is Result.Success -> read.value?.let { status ->
                    if (status.attempt == ScreenCredentialAttempt.Armed) Readiness.Ready(ScreenCredentialState(status.kind))
                    else Readiness.Partial(CredentialAttention(status.kind))
                } ?: Readiness.NotSetUp
                is Result.Failure -> Readiness.Partial(CredentialAttention())
            }
        }
    }

    private fun applyReserveFailure(failure: ReserveCredentialFailure) {
        stateful.update {
            when (failure) {
                ReserveCredentialFailure.Missing -> Readiness.NotSetUp
                is ReserveCredentialFailure.NotArmed -> Readiness.Partial(CredentialAttention(failure.kind))
                ReserveCredentialFailure.Damaged -> Readiness.Partial(CredentialAttention())
                is ReserveCredentialFailure.WriteFailed -> Readiness.Partial(CredentialAttention(failure.kind))
            }
        }
    }

    private fun required() = DeviceError("screen_unlock_required", "Save a screen PIN or password in Settings.")

    private fun unlockFailed() = DeviceError("screen_unlock_failed", "Screen unlock was not confirmed. Replace the screen credential in Settings.")
}
