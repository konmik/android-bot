package com.zoffl.mybot.gateway.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.view.KeyCharacterMap
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.writeAtomically
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

enum class ScreenCredentialAttempt { Armed, Reserved }

class ScreenCredentialRecord(
    val kind: CredentialKind,
    val secret: CharArray,
    val attempt: ScreenCredentialAttempt,
) : Closeable {
    override fun close() { secret.fill('\u0000') }
}

class ScreenCredentialStore(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val file by lazy { AtomicFile(File(context.noBackupFilesDir, "screen-credential")) }
    private val alias = "${context.packageName}.screen-credential"

    suspend fun validateKeyboardInput(secret: CharArray): Result<Unit, String> = withContext(ioDispatcher) {
        val supported = captureResult("The screen password contains unsupported characters.") {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(secret) != null
        }.getOrElse { return@withContext Result.Failure(it) }
        if (supported) Result.Success(Unit) else Result.Failure("The screen password contains unsupported characters.")
    }

    suspend fun read(): Result<ScreenCredentialRecord?, String> = withContext(ioDispatcher) {
        if (!file.baseFile.exists()) return@withContext Result.Success(null)
        val encrypted = captureResult("Could not read the screen credential.") { file.readFully() }
            .getOrElse { return@withContext Result.Failure(it) }
        if (encrypted.size !in 44..1024) return@withContext Result.Failure("The screen credential is damaged.")
        val secretKey = key(create = false).getOrElse { return@withContext Result.Failure(it) }
        val plain = captureResult("Could not decrypt the screen credential.") {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
                updateAAD(alias.toByteArray())
                doFinal(encrypted, 12, encrypted.size - 12)
            }
        }.getOrElse { return@withContext Result.Failure(it) }
        try {
            captureResult("The screen credential is damaged.") {
                DataInputStream(ByteArrayInputStream(plain)).use { data ->
                    if (data.readInt() != 1) return@withContext Result.Failure("The screen credential is damaged.")
                    val kind = CredentialKind.entries.getOrNull(data.readInt())
                        ?: return@withContext Result.Failure("The screen credential is damaged.")
                    val attempt = ScreenCredentialAttempt.entries.getOrNull(data.readInt())
                        ?: return@withContext Result.Failure("The screen credential is damaged.")
                    val size = data.readInt()
                    if (if (kind == CredentialKind.None) size != 0 else size !in 4..64) {
                        return@withContext Result.Failure("The screen credential is damaged.")
                    }
                    ScreenCredentialRecord(kind, CharArray(size) { data.readChar() }, attempt)
                }
            }
        } finally {
            plain.fill(0)
        }
    }

    suspend fun write(record: ScreenCredentialRecord): Result<Unit, String> = withContext(ioDispatcher) {
        val plain = ByteBuffer.allocate(16 + record.secret.size * 2).apply {
            putInt(1)
            putInt(record.kind.ordinal)
            putInt(record.attempt.ordinal)
            putInt(record.secret.size)
            record.secret.forEach { putChar(it) }
        }.array()
        try {
            val secretKey = key(create = true).getOrElse { return@withContext Result.Failure(it) }
            val encrypted = captureResult("Could not encrypt the screen credential.") {
                Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.ENCRYPT_MODE, secretKey)
                    updateAAD(alias.toByteArray())
                    iv + doFinal(plain)
                }
            }.getOrElse { return@withContext Result.Failure(it) }
            file.writeAtomically({ "Could not save the screen credential." }) { stream ->
                stream.write(encrypted)
                stream.fd.sync()
            }.handleFailure { return@withContext Result.Failure(it) }
            val verified = captureResult("Could not verify the screen credential.") { file.readFully().contentEquals(encrypted) }
                .getOrElse { return@withContext Result.Failure(it) }
            if (verified) Result.Success(Unit) else Result.Failure("Could not verify the screen credential.")
        } finally {
            plain.fill(0)
        }
    }

    suspend fun delete(): Result<Unit, String> = withContext(ioDispatcher) {
        val removed = captureResult("Could not remove the screen credential.") {
            file.delete()
            !file.baseFile.exists()
        }
        if (removed is Result.Success && removed.value) Result.Success(Unit)
        else Result.Failure("Could not remove the screen credential.")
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
