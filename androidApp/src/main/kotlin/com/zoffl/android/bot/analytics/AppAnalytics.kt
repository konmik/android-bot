package com.zoffl.android.bot.analytics

import android.content.Context
import android.os.Bundle
import androidx.core.content.edit
import com.google.firebase.FirebaseApp
import com.google.firebase.analytics.FirebaseAnalytics

private const val PREFERENCES = "app_analytics"

private fun analyticsBundle(params: Map<String, String>): Bundle? {
    if (params.isEmpty()) return null
    val bundle = Bundle()
    for ((key, value) in params) bundle.putString(key, value)
    return bundle
}

class AppAnalytics(private val context: Context) {
    fun log(event: AppEvent) {
        if (FirebaseApp.getApps(context).isEmpty()) return
        val mapped = toFirebaseEvent(event)
        FirebaseAnalytics.getInstance(context).logEvent(mapped.name, analyticsBundle(mapped.params))
    }

    fun logOnce(event: AppEvent) {
        if (FirebaseApp.getApps(context).isEmpty()) return
        val mapped = toFirebaseEvent(event)
        if (!claimOnce(mapped.name)) return
        FirebaseAnalytics.getInstance(context).logEvent(mapped.name, analyticsBundle(mapped.params))
    }

    private fun claimOnce(name: String): Boolean {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (prefs.getBoolean(name, false)) return false
        prefs.edit { putBoolean(name, true) }
        return true
    }
}
