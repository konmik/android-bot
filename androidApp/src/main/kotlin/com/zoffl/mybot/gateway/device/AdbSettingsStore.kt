package com.zoffl.mybot.gateway.device

import android.content.Context
import androidx.core.content.edit
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult

class AdbSettingsStore(private val context: Context) {
    fun isAutoConnectEnabled(): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setAutoConnectEnabled(enabled: Boolean): Result<Unit, String> =
        captureResult({ error ->
            error.message ?: if (enabled) "Could not enable automatic Android debugging."
            else "Could not disable automatic Android debugging."
        }) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit { putBoolean(KEY_ENABLED, enabled) }
        }

    companion object {
        private const val PREFERENCES = "adb"
        private const val KEY_ENABLED = "enabled"
    }
}
