package com.zoffl.mybot.gateway.device

import android.content.Context
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.commitChanges
import com.zoffl.mybot.util.flatMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

class AdbSettingsStore(private val context: Context, private val ioDispatcher: CoroutineDispatcher) {
    suspend fun isAutoConnectEnabled(): Result<Boolean, String> = withContext(ioDispatcher) {
        captureResult("Could not read Android debugging settings.") {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)
        }
    }

    suspend fun setAutoConnectEnabled(enabled: Boolean): Result<Unit, String> = withContext(ioDispatcher) {
        val message = if (enabled) "Could not enable automatic Android debugging."
        else "Could not disable automatic Android debugging."
        captureResult({ it.message ?: message }) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).commitChanges(message) {
                putBoolean(KEY_ENABLED, enabled)
            }
        }.flatMap { it }
    }

    private companion object {
        const val PREFERENCES = "adb"
        const val KEY_ENABLED = "enabled"
    }
}
