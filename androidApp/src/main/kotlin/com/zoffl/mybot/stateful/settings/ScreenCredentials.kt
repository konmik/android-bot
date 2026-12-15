package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.gateway.settings.ReserveCredentialFailure
import com.zoffl.mybot.gateway.settings.ScreenCredentialAttempt
import com.zoffl.mybot.gateway.settings.ScreenCredentialStore
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ScreenCredentials(
    private val store: ScreenCredentialStore,
    private val hiddenApps: HiddenApps,
    private val screen: ScreenStatus,
    dispatchers: AppDispatchers,
) {
    private val operations = Mutex()
    private val stateful: Stateful<CredentialStatus> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = Readiness.Loading,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<CredentialStatus> = stateful.state

    suspend fun initialize() = operations.withLock {
        if (state.value == Readiness.Loading) refreshLocked()
    }

    suspend fun save(kind: CredentialKind, secret: String): Result<Unit, String> = operations.withLock {
        when (val saved = store.save(kind, secret)) {
            is Result.Success -> {
                stateful.update { Readiness.Ready(ScreenCredentialState(kind)) }
                saved
            }
            is Result.Failure -> {
                refreshLocked()
                saved
            }
        }
    }

    suspend fun remove(): Result<Unit, String> = operations.withLock {
        when (val removed = store.delete()) {
            is Result.Success -> {
                stateful.update { Readiness.NotSetUp }
                removed
            }
            is Result.Failure -> {
                stateful.update { Readiness.Partial(CredentialAttention()) }
                removed
            }
        }
    }

    suspend fun requireUnlocked(owner: String): Result<Unit, DeviceError> = operations.withLock {
        if (state.value == Readiness.Loading) refreshLocked()
        val unlockedNow = screen.unlocked().getOrElse { return@withLock Result.Failure(unlockFailed()) }
        if (unlockedNow) {
            when (val armed = store.requireArmed()) {
                is Result.Success -> {
                    stateful.update { Readiness.Ready(ScreenCredentialState(armed.value)) }
                    if (screen.unlocked().getOrElse { false }) return@withLock Result.Success(Unit)
                }
                is Result.Failure -> {
                    applyReserveFailure(armed.error)
                    return@withLock Result.Failure(required())
                }
            }
        }
        val reserved = store.reserve().getOrElse { failure ->
            applyReserveFailure(failure)
            return@withLock Result.Failure(if (failure is ReserveCredentialFailure.WriteFailed) unlockFailed() else required())
        }
        var confirmed = false
        try {
            hiddenApps.unlockScreen(owner, DisplayPolicy.PhysicalAllowed, reserved.kind, reserved.secret).handleFailure { error ->
                return@withLock Result.Failure(if (error.code.startsWith("screen_unlock_")) error else unlockFailed())
            }
            if (!screen.unlocked().getOrElse { false }) return@withLock Result.Failure(unlockFailed())
            store.confirm(reserved).handleFailure { return@withLock Result.Failure(unlockFailed()) }
            confirmed = true
            stateful.update { Readiness.Ready(ScreenCredentialState(reserved.kind)) }
            Result.Success(Unit)
        } finally {
            if (!confirmed) withContext(NonCancellable) {
                stateful.update { Readiness.Partial(CredentialAttention(reserved.kind)) }
            }
        }
    }

    private suspend fun refreshLocked() {
        val read = store.readStatus()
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
