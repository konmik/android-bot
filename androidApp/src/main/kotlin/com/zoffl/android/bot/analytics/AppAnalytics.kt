package com.zoffl.android.bot.analytics

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import com.google.firebase.FirebaseApp
import com.google.firebase.analytics.FirebaseAnalytics
import com.zoffl.android.bot.gateway.settings.TelemetrySettingsStore
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val PREFERENCES = "app_analytics"
private const val ANALYTICS_METADATA_KEY = "firebase_analytics_collection_enabled"

private fun analyticsBundle(params: Map<String, String>): Bundle? {
    if (params.isEmpty()) return null
    val bundle = Bundle()
    for ((key, value) in params) bundle.putString(key, value)
    return bundle
}

private fun readBuildAnalyticsEnabled(context: Context): Result<Boolean, String> =
    captureResult("Could not read analytics metadata.") {
        val info = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        info.metaData?.getBoolean(ANALYTICS_METADATA_KEY, false) == true
    }

class AppAnalytics(
    private val context: Context,
    private val telemetryStore: TelemetrySettingsStore,
    private val dispatchers: AppDispatchers,
) {
    private val lock = Mutex()

    suspend fun setCollectionEnabled(enabled: Boolean): Result<Unit, String> =
        withContext(dispatchers.io) {
            lock.withLock { applyCollectionEnabled(enabled) }
        }

    suspend fun log(event: AppEvent): Result<Unit, String> = withContext(dispatchers.io) {
        lock.withLock { dispatchEvent(event, once = false) }
    }

    suspend fun logOnce(event: AppEvent): Result<Unit, String> = withContext(dispatchers.io) {
        lock.withLock { dispatchEvent(event, once = true) }
    }

    private fun applyCollectionEnabled(enabled: Boolean): Result<Unit, String> {
        if (FirebaseApp.getApps(context).isEmpty()) return Result.Success(Unit)
        return readBuildAnalyticsEnabled(context).flatMap { buildEnabled ->
            captureResult("Could not update analytics setting.") {
                val analytics = FirebaseAnalytics.getInstance(context)
                analytics.setAnalyticsCollectionEnabled(enabled && buildEnabled)
                if (!enabled) analytics.resetAnalyticsData()
            }
        }
    }

    private suspend fun dispatchEvent(event: AppEvent, once: Boolean): Result<Unit, String> =
        telemetryStore.isEnabled().flatMap { enabled ->
            if (!enabled || FirebaseApp.getApps(context).isEmpty()) Result.Success(Unit)
            else logMappedEvent(toFirebaseEvent(event), once)
        }

    private fun logMappedEvent(mapped: FirebaseEvent, once: Boolean): Result<Unit, String> =
        if (once) claimOnce(mapped.name).flatMap { claimed -> if (claimed) sendEvent(mapped) else Result.Success(Unit) }
        else sendEvent(mapped)

    private fun sendEvent(mapped: FirebaseEvent): Result<Unit, String> =
        captureResult("Could not log analytics event.") {
            FirebaseAnalytics.getInstance(context).logEvent(mapped.name, analyticsBundle(mapped.params))
        }

    private fun claimOnce(name: String): Result<Boolean, String> =
        captureResult("Could not save analytics event state.") {
            val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            if (prefs.getBoolean(name, false)) return@captureResult Result.Success(false)
            val editor = prefs.edit()
            editor.putBoolean(name, true)
            if (!editor.commit()) {
                return@captureResult Result.Failure("Could not save analytics event state.")
            }
            Result.Success(true)
        }.flatMap { it }
}
