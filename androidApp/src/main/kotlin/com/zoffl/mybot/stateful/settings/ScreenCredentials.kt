package com.zoffl.mybot.stateful.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.view.KeyCharacterMap
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.writeAtomically
import java.io.Closeable
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext



class ScreenCredentials(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) {
    enum class Attempt { Armed, Reserved }
    private enum class AttemptPhase { Ready, ReservationFailed, Reserved, Confirmed, Finished }

    class Record(val kind: CredentialKind, val secret: CharArray, val attempt: Attempt) : Closeable {
        override fun close() { secret.fill('\u0000') }
    }

    private val file by lazy { AtomicFile(File(context.noBackupFilesDir, "screen-credential")) }
    private val alias = "${context.packageName}.screen-credential"
    private val lock = Mutex()
    private val mutableState = MutableStateFlow<CredentialStatus>(Readiness.Loading)
    val state = mutableState.asStateFlow()

    suspend fun initialize() = withContext(ioDispatcher) { lock.withLock { load() } }

    suspend fun save(draft: ScreenCredentialDraft): Result<Unit, String> = withContext(ioDispatcher) {
        val secret = draft.copyCharacters()
        try {
            if (draft.kind == CredentialKind.None) {
                if (secret.isNotEmpty()) return@withContext Result.Failure("No screen credential is needed.")
            } else {
                if (secret.size !in 4..64) return@withContext Result.Failure("Enter 4 to 64 characters.")
                if (draft.kind == CredentialKind.Pin && secret.any { it !in '0'..'9' }) return@withContext Result.Failure("A PIN contains only digits.")
                if (secret.any { it.isISOControl() }) return@withContext Result.Failure("The screen password contains unsupported characters.")
                val supported = captureResult("The screen password contains unsupported characters.") {
                    KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(secret) != null
                }.getOrElse { return@withContext Result.Failure(it) }
                if (!supported) return@withContext Result.Failure("The screen password contains unsupported characters.")
            }
            lock.withLock {
                when (val saved = write(Record(draft.kind, secret, Attempt.Armed))) {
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
        } finally { secret.fill('\u0000'); draft.close() }
    }

    suspend fun remove(): Result<Unit, String> = withContext(ioDispatcher) {
        lock.withLock {
            val removed = captureResult("Could not remove the screen credential.") {
                file.delete()
                !file.baseFile.exists()
            }
            if (removed !is Result.Success || !removed.value) {
                mutableState.value = Readiness.Partial(CredentialAttention())
                Result.Failure("Could not remove the screen credential.")
            } else {
                mutableState.value = Readiness.NotSetUp
                Result.Success(Unit)
            }
        }
    }

    inner class CredentialAttempt(private val record: Record) {
        val kind get() = record.kind
        val secret get() = record.secret
        private var phase = AttemptPhase.Ready

        fun reserve(): Result<Unit, String> {
            if (phase != AttemptPhase.Ready) return Result.Failure("The unlock attempt cannot be reserved.")
            phase = AttemptPhase.ReservationFailed
            return write(Record(record.kind, record.secret, Attempt.Reserved)).map { phase = AttemptPhase.Reserved }
        }

        fun confirm(): Result<Unit, String> {
            if (phase != AttemptPhase.Reserved) return Result.Failure("The unlock attempt has no reservation.")
            return write(Record(record.kind, record.secret, Attempt.Armed)).map { phase = AttemptPhase.Confirmed }
        }

        fun finish() {
            if (phase == AttemptPhase.ReservationFailed || phase == AttemptPhase.Reserved) {
                mutableState.value = Readiness.Partial(CredentialAttention(record.kind))
            }
            phase = AttemptPhase.Finished
        }
    }

    suspend fun useCredential(action: suspend (CredentialAttempt) -> Result<Unit, DeviceError>): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        lock.withLock {
            load()
            if (mutableState.value !is Readiness.Ready) return@withLock Result.Failure(required())
            val record = read().getOrElse {
                mutableState.value = Readiness.Partial(CredentialAttention())
                return@withLock Result.Failure(required())
            }
            record.use {
                if (record.attempt != Attempt.Armed) {
                    mutableState.value = Readiness.Partial(CredentialAttention(record.kind))
                    return@withLock Result.Failure(required())
                }
                val attempt = CredentialAttempt(record)
                try { action(attempt) } finally { attempt.finish() }
            }
        }
    }

    private fun load() {
        when (state.value) {
            Readiness.Loading -> Unit
            is Readiness.Ready, is Readiness.Partial, Readiness.NotSetUp -> return
        }
        mutableState.value = if (!file.baseFile.exists()) Readiness.NotSetUp else when (val read = read()) {
            is Result.Success -> read.value.use { if (it.attempt == Attempt.Armed) Readiness.Ready(ScreenCredentialState(it.kind)) else Readiness.Partial(CredentialAttention(it.kind)) }
            is Result.Failure -> Readiness.Partial(CredentialAttention())
        }
    }

    private fun key(create: Boolean): Result<SecretKey, String> {
        val store = captureResult("Could not access the screen credential key.") { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
            .getOrElse { return Result.Failure(it) }
        val existing = captureResult("Could not access the screen credential key.") { store.getKey(alias, null) as? SecretKey }
            .getOrElse { return Result.Failure(it) }
        if (existing != null) return Result.Success(existing)
        if (!create) return Result.Failure("The screen credential key is missing.")
        return captureResult("Could not create the screen credential key.") {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build())
            }.generateKey()
        }
    }

    private fun write(record: Record): Result<Unit, String> {
        val plain = ByteBuffer.allocate(16 + record.secret.size * 2).apply {
            putInt(1)
            putInt(record.kind.ordinal)
            putInt(record.attempt.ordinal)
            putInt(record.secret.size)
            record.secret.forEach { putChar(it) }
        }.array()
        try {
            val secretKey = key(true).getOrElse { return Result.Failure(it) }
            val encrypted = captureResult("Could not encrypt the screen credential.") {
                Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.ENCRYPT_MODE, secretKey)
                    updateAAD(alias.toByteArray())
                    iv + doFinal(plain)
                }
            }.getOrElse { return Result.Failure(it) }
            file.writeAtomically({ "Could not save the screen credential." }) { stream ->
                stream.write(encrypted)
                stream.fd.sync()
            }.handleFailure { return Result.Failure(it) }
            val verified = captureResult("Could not verify the screen credential.") { file.readFully().contentEquals(encrypted) }
                .getOrElse { return Result.Failure(it) }
            return if (verified) Result.Success(Unit) else Result.Failure("Could not verify the screen credential.")
        } finally { plain.fill(0) }
    }

    private fun read(): Result<Record, String> {
        val encrypted = captureResult("Could not read the screen credential.") { file.readFully() }.getOrElse { return Result.Failure(it) }
        if (encrypted.size !in 44..1024) return Result.Failure("The screen credential is damaged.")
        val secretKey = key(false).getOrElse { return Result.Failure(it) }
        val plain = captureResult("Could not decrypt the screen credential.") {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
                updateAAD(alias.toByteArray())
                doFinal(encrypted, 12, encrypted.size - 12)
            }
        }.getOrElse { return Result.Failure(it) }
        try {
            return captureResult("The screen credential is damaged.") {
                DataInputStream(ByteArrayInputStream(plain)).use { data ->
                    if (data.readInt() != 1) return Result.Failure("The screen credential is damaged.")
                    val kind = CredentialKind.entries.getOrNull(data.readInt()) ?: return Result.Failure("The screen credential is damaged.")
                    val attempt = Attempt.entries.getOrNull(data.readInt()) ?: return Result.Failure("The screen credential is damaged.")
                    val size = data.readInt()
                    if (if (kind == CredentialKind.None) size != 0 else size !in 4..64) return Result.Failure("The screen credential is damaged.")
                    Record(kind, CharArray(size) { data.readChar() }, attempt)
                }
            }
        } finally { plain.fill(0) }
    }

    private fun required() = DeviceError("screen_unlock_required", "Save a screen PIN or password in Settings.")
}
