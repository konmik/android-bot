package com.zoffl.mybot.gateway.device

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.commitChanges
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class InputRecoveryRecord(val previous: String, val enabled: String)

class AdbInputRecoveryStore(private val context: Context, private val ioDispatcher: CoroutineDispatcher) {
    private val gate = Mutex()

    fun expectedImeComponent(): String =
        ComponentName(context.packageName, "com.zoffl.mybot.service.device.AdbInputMethod").flattenToShortString()

    suspend fun currentDefaultIme(): Result<String?, String> = withContext(ioDispatcher) {
        captureResult("Could not read default input method.") {
            Settings.Secure.getString(context.contentResolver, "default_input_method")
        }
    }

    suspend fun read(): Result<InputRecoveryRecord, String> = withContext(ioDispatcher) {
        gate.withLock {
            captureResult("Could not read input recovery.") {
                val prefs = context.getSharedPreferences("adb-input-recovery", 0)
                InputRecoveryRecord(prefs.getString("previous", "").orEmpty(), prefs.getString("enabled", "").orEmpty())
            }
        }
    }

    suspend fun save(previous: String?, enabled: String?): Result<Unit, String> = withContext(ioDispatcher) {
        gate.withLock {
            captureResult("Could not save input recovery.") { context.getSharedPreferences("adb-input-recovery", 0) }.let { res ->
                when (res) {
                    is Result.Failure -> res
                    is Result.Success -> res.value.commitChanges("Could not save input recovery.") {
                        putString("previous", previous)
                        putString("enabled", enabled)
                    }
                }
            }
        }
    }

    suspend fun clear(): Result<Unit, String> = withContext(ioDispatcher) {
        gate.withLock {
            captureResult("Could not clear input recovery.") { context.getSharedPreferences("adb-input-recovery", 0) }.let { res ->
                when (res) {
                    is Result.Failure -> res
                    is Result.Success -> res.value.commitChanges("Could not clear input recovery.") { clear() }
                }
            }
        }
    }
}
