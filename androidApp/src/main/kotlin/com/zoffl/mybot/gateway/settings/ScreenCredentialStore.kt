package com.zoffl.mybot.gateway.settings

import com.zoffl.mybot.util.AppDispatchers
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.view.KeyCharacterMap
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.writeAtomically
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class CredentialKind { Pin, Password, None }

enum class ScreenCredentialAttempt { Armed, Reserved }

data class StoredCredentialStatus(val kind: CredentialKind, val attempt: ScreenCredentialAttempt)

data class ReservedScreenCredential(val version: Long, val kind: CredentialKind, val secret: String)

sealed interface ReserveCredentialFailure {
    data object Missing : ReserveCredentialFailure
    data class NotArmed(val kind: CredentialKind) : ReserveCredentialFailure
    data object Damaged : ReserveCredentialFailure
    data class WriteFailed(val kind: CredentialKind) : ReserveCredentialFailure
}

class ScreenCredentialStore(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    private class StoredRecord(val kind: CredentialKind, val secret: CharArray, val attempt: ScreenCredentialAttempt) {
        fun clear() { secret.fill('\u0000') }
    }

    private val gate = Mutex()
    private val file by lazy { AtomicFile(File(context.noBackupFilesDir, "screen-credential")) }
    private val alias = "${context.packageName}.screen-credential"
    private var version = 0L

    suspend fun readStatus(): Result<StoredCredentialStatus?, String> = withContext(dispatchers.io) {
        gate.withLock {
            val record = readLocked().getOrElse { return@withLock Result.Failure(it) } ?: return@withLock Result.Success(null)
            try { Result.Success(StoredCredentialStatus(record.kind, record.attempt)) } finally { record.clear() }
        }
    }

    suspend fun save(kind: CredentialKind, secret: String): Result<Unit, String> = withContext(dispatchers.io) {
        val chars = secret.toCharArray()
        try {
            validateChars(kind, chars).handleFailure { return@withContext Result.Failure(it) }
            gate.withLock {
                writeLocked(kind, chars, ScreenCredentialAttempt.Armed).handleFailure { return@withLock Result.Failure(it) }
                version++
                Result.Success(Unit)
            }
        } finally {
            chars.fill('\u0000')
        }
    }

    suspend fun delete(): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock {
            val removed = captureResult("Could not remove the screen credential.") { file.delete(); !file.baseFile.exists() }
            if (removed is Result.Success && removed.value) { version++; Result.Success(Unit) }
            else Result.Failure("Could not remove the screen credential.")
        }
    }

    suspend fun requireArmed(): Result<CredentialKind, ReserveCredentialFailure> = withContext(dispatchers.io) {
        gate.withLock {
            val record = readLocked().getOrElse { return@withLock Result.Failure(ReserveCredentialFailure.Damaged) }
                ?: return@withLock Result.Failure(ReserveCredentialFailure.Missing)
            try {
                if (record.attempt != ScreenCredentialAttempt.Armed) Result.Failure(ReserveCredentialFailure.NotArmed(record.kind))
                else Result.Success(record.kind)
            } finally { record.clear() }
        }
    }

    suspend fun reserve(): Result<ReservedScreenCredential, ReserveCredentialFailure> = withContext(dispatchers.io) {
        gate.withLock {
            val record = readLocked().getOrElse { return@withLock Result.Failure(ReserveCredentialFailure.Damaged) }
                ?: return@withLock Result.Failure(ReserveCredentialFailure.Missing)
            try {
                if (record.attempt != ScreenCredentialAttempt.Armed) return@withLock Result.Failure(ReserveCredentialFailure.NotArmed(record.kind))
                writeLocked(record.kind, record.secret, ScreenCredentialAttempt.Reserved)
                    .handleFailure { return@withLock Result.Failure(ReserveCredentialFailure.WriteFailed(record.kind)) }
                val token = ++version
                Result.Success(ReservedScreenCredential(token, record.kind, String(record.secret)))
            } finally { record.clear() }
        }
    }

    suspend fun confirm(reserved: ReservedScreenCredential): Result<Unit, String> = withContext(dispatchers.io) {
        val chars = reserved.secret.toCharArray()
        try {
            gate.withLock {
                if (version != reserved.version) return@withLock Result.Failure("The unlock attempt has no reservation.")
                writeLocked(reserved.kind, chars, ScreenCredentialAttempt.Armed).handleFailure { return@withLock Result.Failure(it) }
                version++
                Result.Success(Unit)
            }
        } finally { chars.fill('\u0000') }
    }

    private fun validateChars(kind: CredentialKind, secret: CharArray): Result<Unit, String> {
        when (kind) {
            CredentialKind.None -> return if (secret.isEmpty()) Result.Success(Unit) else Result.Failure("No screen credential is needed.")
            CredentialKind.Pin -> {
                if (secret.size !in 4..64) return Result.Failure("Enter 4 to 64 characters.")
                if (secret.any { it !in '0'..'9' }) return Result.Failure("A PIN contains only digits.")
            }
            CredentialKind.Password -> {
                if (secret.size !in 4..64) return Result.Failure("Enter 4 to 64 characters.")
                if (secret.any { it.code !in 0x20..0x7E }) return Result.Failure("The screen password contains unsupported characters.")
            }
        }
        val supported = captureResult("The screen password contains unsupported characters.") {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(secret) != null
        }.getOrElse { return Result.Failure(it) }
        return if (supported) Result.Success(Unit) else Result.Failure("The screen password contains unsupported characters.")
    }

    private fun readLocked(): Result<StoredRecord?, String> {
        if (!file.baseFile.exists()) return Result.Success(null)
        val encrypted = captureResult("Could not read the screen credential.") { file.readFully() }
            .getOrElse { return Result.Failure(it) }
        if (encrypted.size !in 44..1024) return Result.Failure("The screen credential is damaged.")
        val secretKey = key(create = false).getOrElse { return Result.Failure(it) }
        val plain = captureResult("Could not decrypt the screen credential.") {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
                updateAAD(alias.toByteArray())
                doFinal(encrypted, 12, encrypted.size - 12)
            }
        }.getOrElse { return Result.Failure(it) }
        return try {
            captureResult("The screen credential is damaged.") {
                DataInputStream(ByteArrayInputStream(plain)).use { data ->
                    if (data.readInt() != 1) return Result.Failure("The screen credential is damaged.")
                    val kind = CredentialKind.entries.getOrNull(data.readInt()) ?: return Result.Failure("The screen credential is damaged.")
                    val attempt = ScreenCredentialAttempt.entries.getOrNull(data.readInt()) ?: return Result.Failure("The screen credential is damaged.")
                    val size = data.readInt()
                    if (if (kind == CredentialKind.None) size != 0 else size !in 4..64) return Result.Failure("The screen credential is damaged.")
                    StoredRecord(kind, CharArray(size) { data.readChar() }, attempt)
                }
            }
        } finally { plain.fill(0) }
    }

    private fun writeLocked(kind: CredentialKind, secret: CharArray, attempt: ScreenCredentialAttempt): Result<Unit, String> {
        val plain = ByteBuffer.allocate(16 + secret.size * 2).apply {
            putInt(1); putInt(kind.ordinal); putInt(attempt.ordinal); putInt(secret.size)
            secret.forEach { putChar(it) }
        }.array()
        return try {
            val secretKey = key(create = true).getOrElse { return Result.Failure(it) }
            val encrypted = captureResult("Could not encrypt the screen credential.") {
                Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.ENCRYPT_MODE, secretKey); updateAAD(alias.toByteArray()); iv + doFinal(plain)
                }
            }.getOrElse { return Result.Failure(it) }
            file.writeAtomically({ "Could not save the screen credential." }) { stream ->
                stream.write(encrypted); stream.fd.sync()
            }.handleFailure { return Result.Failure(it) }
            val verified = captureResult("Could not verify the screen credential.") { file.readFully().contentEquals(encrypted) }
                .getOrElse { return Result.Failure(it) }
            if (verified) Result.Success(Unit) else Result.Failure("Could not verify the screen credential.")
        } finally { plain.fill(0) }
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
}
