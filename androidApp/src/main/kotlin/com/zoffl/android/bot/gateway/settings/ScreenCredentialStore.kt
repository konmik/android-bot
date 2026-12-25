package com.zoffl.android.bot.gateway.settings

import com.zoffl.android.bot.util.AppDispatchers
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.view.KeyCharacterMap
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.writeAtomically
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
        if (kind == CredentialKind.None) return validateNoCredential(secret)
        val formatError = validateSecretFormat(kind, secret)
        if (formatError != null) return Result.Failure(formatError)
        return validateVirtualKeyboardSupport(secret)
    }

    private fun validateNoCredential(secret: CharArray): Result<Unit, String> =
        if (secret.isEmpty()) Result.Success(Unit) else Result.Failure("No screen credential is needed.")

    private fun validateSecretFormat(kind: CredentialKind, secret: CharArray): String? {
        if (secret.size !in 4..64) return "Enter 4 to 64 characters."
        return if (kind == CredentialKind.Pin) validatePinDigits(secret) else validatePasswordAscii(secret)
    }

    private fun validatePinDigits(secret: CharArray): String? {
        for (ch in secret) {
            if (ch !in '0'..'9') return "A PIN contains only digits."
        }
        return null
    }

    private fun validatePasswordAscii(secret: CharArray): String? {
        for (ch in secret) {
            if (ch.code !in 0x20..0x7E) return "The screen password contains unsupported characters."
        }
        return null
    }

    private fun validateVirtualKeyboardSupport(secret: CharArray): Result<Unit, String> {
        val supported = captureResult("The screen password contains unsupported characters.") {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(secret) != null
        }
        if (supported is Result.Failure) return supported
        return if ((supported as Result.Success).value) Result.Success(Unit)
        else Result.Failure("The screen password contains unsupported characters.")
    }

    private fun readLocked(): Result<StoredRecord?, String> {
        val encryptedResult = readEncryptedBytes()
        if (encryptedResult is Result.Failure) return encryptedResult
        val encrypted = (encryptedResult as Result.Success).value ?: return Result.Success(null)
        val plainResult = decryptPayload(encrypted)
        if (plainResult is Result.Failure) return plainResult
        return decodePlainRecord((plainResult as Result.Success).value)
    }

    private fun readEncryptedBytes(): Result<ByteArray?, String> {
        if (!file.baseFile.exists()) return Result.Success(null)
        val encrypted = captureResult("Could not read the screen credential.") { file.readFully() }
        if (encrypted is Result.Failure) return encrypted
        val bytes = (encrypted as Result.Success).value
        if (bytes.size !in 44..1024) return damagedCredential()
        return Result.Success(bytes)
    }

    private fun decryptPayload(encrypted: ByteArray): Result<ByteArray, String> {
        val secretKey = key(create = false)
        if (secretKey is Result.Failure) return secretKey
        return captureResult("Could not decrypt the screen credential.") {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, (secretKey as Result.Success).value, GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
                updateAAD(alias.toByteArray())
                doFinal(encrypted, 12, encrypted.size - 12)
            }
        }
    }

    private fun decodePlainRecord(plain: ByteArray): Result<StoredRecord?, String> = try {
        captureResult("The screen credential is damaged.") { parsePlainRecord(plain) }.getOrElse { Result.Failure(it) }
    } finally {
        plain.fill(0)
    }

    private fun parsePlainRecord(plain: ByteArray): Result<StoredRecord, String> =
        DataInputStream(ByteArrayInputStream(plain)).use { data ->
            if (data.readInt() != 1) return damagedCredential()
            readRecordFields(data)
        }

    private fun readRecordFields(data: DataInputStream): Result<StoredRecord, String> {
        val kind = CredentialKind.entries.getOrNull(data.readInt()) ?: return damagedCredential()
        val attempt = ScreenCredentialAttempt.entries.getOrNull(data.readInt()) ?: return damagedCredential()
        val size = data.readInt()
        if (!isValidStoredSize(kind, size)) return damagedCredential()
        return Result.Success(StoredRecord(kind, readSecretChars(data, size), attempt))
    }

    private fun isValidStoredSize(kind: CredentialKind, size: Int): Boolean {
        if (kind == CredentialKind.None) return size == 0
        return size in 4..64
    }

    private fun readSecretChars(data: DataInputStream, size: Int): CharArray = CharArray(size) { data.readChar() }

    private fun damagedCredential(): Result.Failure<String> = Result.Failure("The screen credential is damaged.")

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
