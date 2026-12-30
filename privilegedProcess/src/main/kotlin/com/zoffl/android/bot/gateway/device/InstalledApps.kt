package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import java.util.Locale
import kotlinx.coroutines.withContext

class InstalledApps(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    @SuppressLint("QueryPermissionsNeeded")
    suspend fun query(searchTerm: String): Result<List<InstalledApp>, DeviceError> = withContext(dispatchers.io) {
        captureResult({ error -> DeviceError("apps_failed", error.message ?: "Could not read installed apps.") }) {
            queryInstalledApps(searchTerm.trim())
        }
    }

    @SuppressLint("QueryPermissionsNeeded")
    private fun queryInstalledApps(term: String): List<InstalledApp> {
        val packages = context.packageManager
        val launchers = packages
            .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .groupBy { it.activityInfo.packageName }
        return packages.getInstalledApplications(0)
            .map { application -> buildInstalledApp(packages, application, launchers[application.packageName].orEmpty()) }
            .filter { app -> matchesTerm(app, term) }
            .sortedWith(compareBy<InstalledApp> { it.name.lowercase(Locale.ROOT) }.thenBy { it.packageName })
    }

    private fun buildInstalledApp(
        packages: PackageManager,
        application: ApplicationInfo,
        activities: List<ResolveInfo>,
    ): InstalledApp = InstalledApp(
        name = packages.getApplicationLabel(application).toString(),
        packageName = application.packageName,
        launchers = activities.map { launcher -> buildLauncher(packages, launcher) }
            .distinctBy { it.component }
            .sortedBy { it.component },
    )

    private fun buildLauncher(packages: PackageManager, launcher: ResolveInfo): InstalledAppLauncher =
        InstalledAppLauncher(
            name = launcher.loadLabel(packages).toString(),
            component = ComponentName(launcher.activityInfo.packageName, launcher.activityInfo.name).flattenToShortString(),
        )

    private fun matchesTerm(app: InstalledApp, term: String): Boolean =
        term.isEmpty() ||
            app.name.contains(term, ignoreCase = true) ||
            app.packageName.contains(term, ignoreCase = true) ||
            app.launchers.any { it.name.contains(term, ignoreCase = true) }
}
