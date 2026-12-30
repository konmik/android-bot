package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.gateway.settings.ReserveCredentialFailure
import com.zoffl.android.bot.gateway.settings.ReservedScreenCredential
import com.zoffl.android.bot.gateway.settings.ScreenCredentialAttempt
import com.zoffl.android.bot.gateway.settings.ScreenCredentialStore
import com.zoffl.android.bot.gateway.settings.ScreenStatus
import com.zoffl.android.bot.gateway.settings.StoredCredentialStatus
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class ScreenCredentials(
    private val store: ScreenCredentialStore,
    private val hiddenApps: HiddenApps,
    private val screen: ScreenStatus,
    private val dispatchers: AppDispatchers,
) {
    private val operations = Mutex()
    private val mutableState = MutableStateFlow<CredentialStatus>(Readiness.Loading)
    val state: StateFlow<CredentialStatus> = mutableState.asStateFlow()

    suspend fun initialize() {
        runBoundedOperation("Could not read screen credential status.") {
            if (mutableState.value is Readiness.Loading) reloadStatusLocked()
            Result.Success(Unit)
        }.handleFailure { }
    }

    suspend fun save(kind: CredentialKind, secret: String): Result<Unit, String> =
        runBoundedOperation("Could not save the screen credential.") {
            saveLocked(kind, secret)
        }

    suspend fun remove(): Result<Unit, String> =
        runBoundedOperation("Could not remove the screen credential.") {
            removeLocked()
        }

    suspend fun requireUnlocked(owner: String): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        operations.withLock {
            if (mutableState.value is Readiness.Loading) reloadStatusLocked()
            val alreadyUnlocked = verifyUnlockedAndArmed().getOrElse { return@withLock Result.Failure(it) }
            if (alreadyUnlocked) Result.Success(Unit) else unlockLockedScreen(owner)
        }
    }

    private suspend fun runBoundedOperation(
        timeoutError: String,
        action: suspend () -> Result<Unit, String>,
    ): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        val outcome = withTimeoutOrNull(30.seconds) {
            withContext(dispatchers.io) {
                operations.withLock { action() }
            }
        }
        if (outcome != null) return outcome
        currentCoroutineContext().ensureActive()
        return Result.Failure(timeoutError)
    }

    private suspend fun saveLocked(kind: CredentialKind, secret: String): Result<Unit, String> {
        val saved = captureResult("Could not save the screen credential.") {
            store.save(kind, secret)
        }.flatMap { it }
        when (saved) {
            is Result.Success -> publishLocked(Readiness.Ready(ScreenCredentialState(kind)))
            is Result.Failure -> reloadStatusLocked()
        }
        return saved
    }

    private suspend fun removeLocked(): Result<Unit, String> {
        val removed = captureResult("Could not remove the screen credential.") {
            store.delete()
        }.flatMap { it }
        when (removed) {
            is Result.Success -> publishLocked(Readiness.NotSetUp)
            is Result.Failure -> publishLocked(Readiness.Partial(CredentialAttention()))
        }
        return removed
    }

    private suspend fun verifyUnlockedAndArmed(): Result<Boolean, DeviceError> {
        val unlockedNow = screen.unlocked().getOrElse { return Result.Failure(unlockFailedError()) }
        if (!unlockedNow) return Result.Success(false)
        return when (val armed = store.requireArmed()) {
            is Result.Success -> {
                publishLocked(Readiness.Ready(ScreenCredentialState(armed.value)))
                Result.Success(isScreenUnlocked())
            }
            is Result.Failure -> {
                publishLocked(reserveFailureStatus(armed.error))
                Result.Failure(credentialRequiredError())
            }
        }
    }

    private suspend fun unlockLockedScreen(owner: String): Result<Unit, DeviceError> {
        val reserved = store.reserve().getOrElse { failure ->
            publishLocked(reserveFailureStatus(failure))
            return Result.Failure(reserveFailureError(failure))
        }
        return performReservedUnlock(owner, reserved)
    }

    private suspend fun performReservedUnlock(
        owner: String,
        reserved: ReservedScreenCredential,
    ): Result<Unit, DeviceError> {
        var confirmed = false
        return try {
            hiddenApps.unlockScreen(owner, DisplayPolicy.PhysicalAllowed, reserved.kind, reserved.secret).handleFailure { error ->
                return Result.Failure(normalizeUnlockError(error))
            }
            if (!isScreenUnlocked()) return Result.Failure(unlockFailedError())
            confirmReservedUnlock(reserved).also { confirmed = it is Result.Success }
        } finally {
            if (!confirmed) publishLocked(Readiness.Partial(CredentialAttention(reserved.kind)))
        }
    }

    private suspend fun confirmReservedUnlock(reserved: ReservedScreenCredential): Result<Unit, DeviceError> =
        withContext(NonCancellable) {
            store.confirm(reserved).handleFailure { return@withContext Result.Failure(unlockFailedError()) }
            publishLocked(Readiness.Ready(ScreenCredentialState(reserved.kind)))
            Result.Success(Unit)
        }

    private suspend fun reloadStatusLocked() {
        val read = captureResult("Could not read screen credential status.") {
            store.readStatus()
        }.flatMap { it }
        publishLocked(statusFromRead(read))
    }

    private fun publishLocked(status: CredentialStatus) {
        mutableState.update { status }
    }

    private suspend fun isScreenUnlocked(): Boolean = screen.unlocked().getOrElse { false }

    private fun normalizeUnlockError(error: DeviceError): DeviceError =
        if (error.code.startsWith("screen_unlock_")) error else unlockFailedError()

    private fun reserveFailureError(failure: ReserveCredentialFailure): DeviceError =
        if (failure is ReserveCredentialFailure.WriteFailed) unlockFailedError() else credentialRequiredError()

    private fun statusFromRead(read: Result<StoredCredentialStatus?, String>): CredentialStatus = when (read) {
        is Result.Failure -> Readiness.Partial(CredentialAttention())
        is Result.Success -> when (val record = read.value) {
            null -> Readiness.NotSetUp
            else -> if (record.attempt == ScreenCredentialAttempt.Armed) {
                Readiness.Ready(ScreenCredentialState(record.kind))
            } else {
                Readiness.Partial(CredentialAttention(record.kind))
            }
        }
    }

    private fun reserveFailureStatus(failure: ReserveCredentialFailure): CredentialStatus = when (failure) {
        ReserveCredentialFailure.Missing -> Readiness.NotSetUp
        is ReserveCredentialFailure.NotArmed -> Readiness.Partial(CredentialAttention(failure.kind))
        ReserveCredentialFailure.Damaged -> Readiness.Partial(CredentialAttention())
        is ReserveCredentialFailure.WriteFailed -> Readiness.Partial(CredentialAttention(failure.kind))
    }

    private fun credentialRequiredError() = DeviceError("screen_unlock_required", "Save a screen PIN or password in Settings.")

    private fun unlockFailedError() = DeviceError("screen_unlock_failed", "Screen unlock was not confirmed. Replace the screen credential in Settings.")
}
