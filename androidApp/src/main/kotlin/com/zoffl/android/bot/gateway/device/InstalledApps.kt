package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

data class InstalledAppLauncher(val name: String, val component: String)

data class InstalledApp(val name: String, val packageName: String, val launchers: List<InstalledAppLauncher>)

class InstalledApps(private val context: Context, private val ioDispatcher: CoroutineDispatcher) {
    @SuppressLint("QueryPermissionsNeeded")
    suspend fun query(query: String): Result<List<InstalledApp>, DeviceError> = withContext(ioDispatcher) {
        captureResult({ error -> DeviceError("apps_failed", error.message ?: "Could not read installed apps.") }) {
            val packages = context.packageManager
            val launchers = packages.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .groupBy { it.activityInfo.packageName }
            val term = query.trim()
            packages.getInstalledApplications(0).map { application ->
                InstalledApp(
                    packages.getApplicationLabel(application).toString(),
                    application.packageName,
                    launchers[application.packageName].orEmpty().map { launcher ->
                        InstalledAppLauncher(
                            launcher.loadLabel(packages).toString(),
                            ComponentName(launcher.activityInfo.packageName, launcher.activityInfo.name).flattenToShortString(),
                        )
                    }.distinctBy { it.component }.sortedBy { it.component },
                )
            }.filter { app ->
                term.isEmpty() || app.name.contains(term, ignoreCase = true) || app.packageName.contains(term, ignoreCase = true) ||
                    app.launchers.any { it.name.contains(term, ignoreCase = true) }
            }.sortedWith(compareBy<InstalledApp> { it.name.lowercase(Locale.ROOT) }.thenBy { it.packageName })
        }
    }
}
