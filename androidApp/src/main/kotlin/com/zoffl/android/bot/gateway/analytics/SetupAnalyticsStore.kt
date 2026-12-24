package com.zoffl.android.bot.gateway.analytics

import android.content.Context
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.commitChanges
import com.zoffl.android.bot.util.flatMap
import kotlinx.coroutines.withContext

class SetupAnalyticsStore(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    suspend fun isSetupCompletedLogged(): Result<Boolean, String> = withContext(dispatchers.io) {
        captureResult("Could not read setup analytics state.") {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_SETUP_COMPLETED_LOGGED, false)
        }
    }

    suspend fun markSetupCompletedLogged(): Result<Unit, String> = withContext(dispatchers.io) {
        captureResult("Could not persist setup analytics state.") {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .commitChanges("Could not persist setup analytics state.") {
                    putBoolean(KEY_SETUP_COMPLETED_LOGGED, true)
                }
        }.flatMap { it }
    }

    private companion object {
        const val PREFERENCES = "app_analytics"
        const val KEY_SETUP_COMPLETED_LOGGED = "setup_completed_logged"
    }
}
