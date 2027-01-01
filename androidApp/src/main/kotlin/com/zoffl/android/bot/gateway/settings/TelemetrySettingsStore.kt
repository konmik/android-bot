package com.zoffl.android.bot.gateway.settings

import android.content.Context
import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class TelemetrySettingsStore(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    private val lock = Mutex()

    suspend fun isEnabled(): Result<Boolean, String> = lock.withLock {
        val error = context.getString(R.string.telemetry_error_load)
        withContext(dispatchers.io) {
            captureResult(error) {
                context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
            }
        }
    }

    suspend fun setEnabled(enabled: Boolean): Result<Unit, String> = lock.withLock {
        val error = context.getString(R.string.telemetry_error_save)
        withContext(dispatchers.io) {
            captureResult(error) {
                val editor = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                editor.putBoolean(KEY_ENABLED, enabled)
                if (editor.commit()) Result.Success(Unit) else Result.Failure(error)
            }.flatMap { it }
        }
    }

    private companion object {
        const val PREFERENCES = "telemetry"
        const val KEY_ENABLED = "enabled"
    }
}
