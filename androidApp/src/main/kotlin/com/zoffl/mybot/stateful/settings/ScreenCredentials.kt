package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.settings.ScreenCredentialAttempt
import com.zoffl.mybot.gateway.settings.ScreenCredentialRecord
import com.zoffl.mybot.gateway.settings.ScreenCredentialStore
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ScreenCredentials(private val store: ScreenCredentialStore) {
    private class ActiveUnlock(val record: ScreenCredentialRecord, var confirmed: Boolean = false)

    private val lock = Mutex()
    private val mutableState = MutableStateFlow<CredentialStatus>(Readiness.Loading)
    val state = mutableState.asStateFlow()
    private var activeUnlock: ActiveUnlock? = null

    suspend fun initialize() = lock.withLock { loadLocked() }

    suspend fun save(draft: ScreenCredentialDraft): Result<Unit, String> {
        val secret = draft.copyCharacters()
        try {
            if (draft.kind == CredentialKind.None) {
                if (secret.isNotEmpty()) return Result.Failure("No screen credential is needed.")
            } else {
                if (secret.size !in 4..64) return Result.Failure("Enter 4 to 64 characters.")
                if (draft.kind == CredentialKind.Pin && secret.any { it !in '0'..'9' }) return Result.Failure("A PIN contains only digits.")
                if (secret.any { it.isISOControl() }) return Result.Failure("The screen password contains unsupported characters.")
                store.validateKeyboardInput(secret).handleFailure { return Result.Failure(it) }
            }
            return lock.withLock {
                when (val saved = store.write(ScreenCredentialRecord(draft.kind, secret, ScreenCredentialAttempt.Armed))) {
                    is Result.Success -> {
                        mutableState.value = Readiness.Ready(ScreenCredentialState(draft.kind))
                        saved
                    }
                    is Result.Failure -> {
                        mutableState.value = Readiness.Partial(CredentialAttention())
                        Result.Failure("Could not save the screen credential.")
                    }
                }
            }
        } finally {
            secret.fill('\u0000')
            draft.close()
        }
    }

    suspend fun remove(): Result<Unit, String> = lock.withLock {
        when (val removed = store.delete()) {
            is Result.Success -> {
                mutableState.value = Readiness.NotSetUp
                removed
            }
            is Result.Failure -> {
                mutableState.value = Readiness.Partial(CredentialAttention())
                removed
            }
        }
    }

    suspend fun requireReady(): Result<Unit, DeviceError> = lock.withLock {
        readArmedLocked().map { it.close() }
    }

    suspend fun reserveUnlock(): Result<ScreenCredentialDraft, DeviceError> {
        lock.lock()
        var handedOff = false
        try {
            val record = readArmedLocked().getOrElse { return Result.Failure(it) }
            try {
                store.write(ScreenCredentialRecord(record.kind, record.secret, ScreenCredentialAttempt.Reserved))
                    .handleFailure {
                        mutableState.value = Readiness.Partial(CredentialAttention(record.kind))
                        return Result.Failure(unlockFailed())
                    }
                val draft = ScreenCredentialDraft(record.kind, record.secret)
                activeUnlock = ActiveUnlock(record)
                handedOff = true
                return Result.Success(draft)
            } finally {
                if (!handedOff) {
                    if (mutableState.value is Readiness.Ready) {
                        mutableState.value = Readiness.Partial(CredentialAttention(record.kind))
                    }
                    record.close()
                }
            }
        } finally {
            if (!handedOff) lock.unlock()
        }
    }

    suspend fun confirmUnlock(): Result<Unit, String> {
        val active = activeUnlock ?: return Result.Failure("The unlock attempt has no reservation.")
        if (active.confirmed) return Result.Failure("The unlock attempt has no reservation.")
        return store.write(ScreenCredentialRecord(active.record.kind, active.record.secret, ScreenCredentialAttempt.Armed))
            .map { active.confirmed = true }
    }

    fun finishUnlock() {
        val active = activeUnlock ?: return
        activeUnlock = null
        try {
            if (!active.confirmed) mutableState.value = Readiness.Partial(CredentialAttention(active.record.kind))
        } finally {
            active.record.close()
            lock.unlock()
        }
    }

    private suspend fun readArmedLocked(): Result<ScreenCredentialRecord, DeviceError> {
        loadLocked()
        if (mutableState.value !is Readiness.Ready) return Result.Failure(required())
        val record = store.read().getOrElse { null } ?: run {
            mutableState.value = Readiness.Partial(CredentialAttention())
            return Result.Failure(required())
        }
        if (record.attempt != ScreenCredentialAttempt.Armed) {
            val kind = record.kind
            record.close()
            mutableState.value = Readiness.Partial(CredentialAttention(kind))
            return Result.Failure(required())
        }
        return Result.Success(record)
    }

    private suspend fun loadLocked() {
        if (state.value != Readiness.Loading) return
        mutableState.value = when (val read = store.read()) {
            is Result.Success -> read.value?.use {
                if (it.attempt == ScreenCredentialAttempt.Armed) Readiness.Ready(ScreenCredentialState(it.kind))
                else Readiness.Partial(CredentialAttention(it.kind))
            } ?: Readiness.NotSetUp
            is Result.Failure -> Readiness.Partial(CredentialAttention())
        }
    }

    private fun required() = DeviceError("screen_unlock_required", "Save a screen PIN or password in Settings.")

    private fun unlockFailed() = DeviceError("screen_unlock_failed", "Screen unlock was not confirmed. Replace the screen credential in Settings.")
}
