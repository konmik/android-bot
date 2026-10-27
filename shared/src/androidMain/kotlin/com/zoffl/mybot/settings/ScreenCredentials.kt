package com.zoffl.mybot.settings

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.view.KeyCharacterMap
import com.zoffl.mybot.device.DeviceFailure
import com.zoffl.mybot.device.HiddenApps
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun interface ScreenUnlock {
    suspend operator fun invoke(owner: String, kind: CredentialKind, secret: CharArray)
}

class ScreenCredentials internal constructor(
    private val context: Context,
    name: String = "screen-credential",
    private val screenUnlocked: () -> Boolean = {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON && !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
    },
    private val unlock: ScreenUnlock = ScreenUnlock(HiddenApps::unlockScreen),
) : ScreenCredentialSettings {
    private enum class Attempt { Armed, Reserved }
    private class Record(val kind: CredentialKind, val secret: CharArray, val attempt: Attempt) : AutoCloseable {
        override fun close() { secret.fill('\u0000') }
    }

    private val file = AtomicFile(File(context.noBackupFilesDir, name))
    private val alias = "${context.packageName}.$name"
    private val lock = Mutex()
    private val mutableStatus = MutableStateFlow<CredentialStatus>(CredentialStatus.Loading)
    override val status = mutableStatus.asStateFlow()
    private var loaded = false

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { lock.withLock { load() } }
    }

    override suspend fun save(draft: ScreenCredentialDraft) = withContext(Dispatchers.IO) {
        val secret = draft.copyCharacters()
        try {
            require(secret.size in 4..64) { "Enter 4 to 64 characters." }
            require(draft.kind != CredentialKind.Pin || secret.all { it in '0'..'9' }) { "A PIN contains only digits." }
            require(secret.none { it.isISOControl() }) { "The screen password contains unsupported characters." }
            require(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(secret) != null) {
                "The screen password contains unsupported characters."
            }
            lock.withLock {
                try {
                    write(Record(draft.kind, secret, Attempt.Armed))
                    loaded = true
                    mutableStatus.value = CredentialStatus.Stored(draft.kind)
                } catch (_: Exception) {
                    mutableStatus.value = CredentialStatus.NeedsAttention()
                    throw IllegalStateException("Could not save the screen credential.")
                }
            }
        } finally { secret.fill('\u0000'); draft.close() }
    }

    override suspend fun remove() = withContext(Dispatchers.IO) {
        lock.withLock {
            mutableStatus.value = CredentialStatus.Missing
            loaded = true
            file.delete()
            if (file.baseFile.exists()) {
                mutableStatus.value = CredentialStatus.NeedsAttention()
                throw IllegalStateException("Could not remove the screen credential.")
            }
        }
    }

    internal suspend fun requireUnlocked(owner: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            load()
            if (mutableStatus.value !is CredentialStatus.Stored) throw required()
            if (screenUnlocked()) return@withLock
            val record = try { read() } catch (_: Exception) {
                mutableStatus.value = CredentialStatus.NeedsAttention()
                throw required()
            }
            record.use {
                if (record.attempt != Attempt.Armed) {
                    mutableStatus.value = CredentialStatus.NeedsAttention(record.kind)
                    throw required()
                }
                var confirmed = false
                try {
                    write(Record(record.kind, record.secret, Attempt.Reserved))
                    currentCoroutineContext().ensureActive()
                    unlock(owner, record.kind, record.secret)
                    currentCoroutineContext().ensureActive()
                    if (!screenUnlocked()) throw failed()
                    write(Record(record.kind, record.secret, Attempt.Armed))
                    confirmed = true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    throw failed()
                } finally {
                    if (!confirmed) mutableStatus.value = CredentialStatus.NeedsAttention(record.kind)
                }
            }
            if (!screenUnlocked()) throw failed()
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        mutableStatus.value = if (!file.baseFile.exists()) CredentialStatus.Missing else try {
            read().use { if (it.attempt == Attempt.Armed) CredentialStatus.Stored(it.kind) else CredentialStatus.NeedsAttention(it.kind) }
        } catch (_: Exception) { CredentialStatus.NeedsAttention() }
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    private fun write(record: Record) {
        val plain = ByteBuffer.allocate(16 + record.secret.size * 2).apply {
            putInt(1)
            putInt(record.kind.ordinal)
            putInt(record.attempt.ordinal)
            putInt(record.secret.size)
            record.secret.forEach { putChar(it) }
        }.array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            cipher.updateAAD(alias.toByteArray())
            val encrypted = cipher.iv + cipher.doFinal(plain)
            val stream = file.startWrite()
            try {
                stream.write(encrypted)
                stream.fd.sync()
                file.finishWrite(stream)
            } catch (error: Throwable) { file.failWrite(stream); throw error }
            check(file.readFully().contentEquals(encrypted))
        } finally { plain.fill(0) }
    }

    private fun read(): Record {
        val encrypted = file.readFully()
        check(encrypted.size in 44..1024)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
        cipher.updateAAD(alias.toByteArray())
        val plain = cipher.doFinal(encrypted, 12, encrypted.size - 12)
        try {
            return DataInputStream(ByteArrayInputStream(plain)).use { data ->
                check(data.readInt() == 1)
                val kind = CredentialKind.entries[data.readInt()]
                val attempt = Attempt.entries[data.readInt()]
                val size = data.readInt()
                check(size in 4..64)
                Record(kind, CharArray(size) { data.readChar() }, attempt)
            }
        } finally { plain.fill(0) }
    }

    private fun required() = DeviceFailure("screen_unlock_required", "Save a screen PIN or password in Settings.")
    private fun failed() = DeviceFailure("screen_unlock_failed", "Screen unlock was not confirmed. Replace the screen credential in Settings.")

    companion object {
        @Volatile private var instance: ScreenCredentials? = null
        fun get(context: Context): ScreenCredentials = instance ?: synchronized(this) {
            instance ?: ScreenCredentials(context.applicationContext).also { instance = it }
        }
    }
}
