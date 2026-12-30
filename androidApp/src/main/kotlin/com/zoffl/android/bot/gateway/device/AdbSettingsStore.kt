package com.zoffl.android.bot.gateway.device

import android.content.Context
import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.commitChanges
import com.zoffl.android.bot.util.flatMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AdbSettingsStore(private val context: Context, private val dispatchers: AppDispatchers) {
    private val lock = Mutex()

    suspend fun isAutoConnectEnabled(): Result<Boolean, String> = lock.withLock {
        readFlag(KEY_ENABLED, "Could not read Android debugging settings.")
    }

    suspend fun setAutoConnectEnabled(enabled: Boolean): Result<Unit, String> = lock.withLock {
        writeFlag(
            KEY_ENABLED,
            enabled,
            if (enabled) "Could not enable automatic Android debugging." else "Could not disable automatic Android debugging.",
        )
    }

    suspend fun isVirtualScreenAlwaysOn(): Result<Boolean, String> = lock.withLock {
        readFlag(KEY_VIRTUAL_SCREEN_ALWAYS_ON, "Could not read virtual screen settings.")
    }

    suspend fun setVirtualScreenAlwaysOn(enabled: Boolean): Result<Unit, String> = lock.withLock {
        writeFlag(KEY_VIRTUAL_SCREEN_ALWAYS_ON, enabled, context.getString(R.string.device_control_error_save_virtual_screen))
    }

    private suspend fun readFlag(key: String, error: String): Result<Boolean, String> = withContext(dispatchers.io) {
        captureResult(error) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(key, false)
        }
    }

    private suspend fun writeFlag(key: String, value: Boolean, error: String): Result<Unit, String> = withContext(dispatchers.io) {
        captureResult({ it.message ?: error }) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).commitChanges(error) {
                putBoolean(key, value)
            }
        }.flatMap { it }
    }

    private companion object {
        const val PREFERENCES = "adb"
        const val KEY_ENABLED = "enabled"
        const val KEY_VIRTUAL_SCREEN_ALWAYS_ON = "virtual_screen_always_on"
    }
}
