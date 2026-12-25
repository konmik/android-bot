package com.zoffl.android.bot.gateway.device

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.commitChanges
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class InputRecoveryRecord(val previous: String, val enabled: String)

class AdbInputRecoveryStore(private val context: Context, private val dispatchers: AppDispatchers) {
    private val gate = Mutex()

    fun expectedImeComponent(): String =
        ComponentName(context.packageName, "com.zoffl.android.bot.AdbInputMethod").flattenToShortString()

    suspend fun currentDefaultIme(): Result<String?, String> = withContext(dispatchers.io) {
        captureResult("Could not read default input method.") {
            runInterruptible { Settings.Secure.getString(context.contentResolver, "default_input_method") }
        }
    }

    suspend fun read(): Result<InputRecoveryRecord, String> = withContext(dispatchers.io) {
        gate.withLock {
            captureResult("Could not read input recovery.") {
                runInterruptible {
                    val prefs = context.getSharedPreferences("adb-input-recovery", 0)
                    InputRecoveryRecord(prefs.getString("previous", "").orEmpty(), prefs.getString("enabled", "").orEmpty())
                }
            }
        }
    }

    suspend fun save(previous: String?, enabled: String?): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock {
            captureResult("Could not save input recovery.") {
                runInterruptible { context.getSharedPreferences("adb-input-recovery", 0) }
            }.let { res ->
                when (res) {
                    is Result.Failure -> res
                    is Result.Success -> runInterruptible {
                        res.value.commitChanges("Could not save input recovery.") {
                            putString("previous", previous)
                            putString("enabled", enabled)
                        }
                    }
                }
            }
        }
    }

    suspend fun clear(): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock {
            captureResult("Could not clear input recovery.") {
                runInterruptible { context.getSharedPreferences("adb-input-recovery", 0) }
            }.let { res ->
                when (res) {
                    is Result.Failure -> res
                    is Result.Success -> runInterruptible {
                        res.value.commitChanges("Could not clear input recovery.") { clear() }
                    }
                }
            }
        }
    }
}
