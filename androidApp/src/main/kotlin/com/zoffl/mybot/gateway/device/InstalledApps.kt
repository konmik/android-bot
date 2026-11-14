package com.zoffl.mybot.gateway.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

object InstalledApps {
    private data class Launcher(val name: String, val component: String)
    private data class App(val name: String, val packageName: String, val launchers: List<Launcher>)

    fun query(context: Context, query: String): Result<JSONObject, DeviceError> =
        captureResult({ error -> DeviceError("apps_failed", error.message ?: "Could not read installed apps.") }) {
            val packages = context.packageManager
            val launchers = packages.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .groupBy { it.activityInfo.packageName }
            val term = query.trim()
            val apps = packages.getInstalledApplications(0).map { application ->
                App(packages.getApplicationLabel(application).toString(), application.packageName,
                    launchers[application.packageName].orEmpty().map { launcher ->
                        Launcher(launcher.loadLabel(packages).toString(),
                            ComponentName(launcher.activityInfo.packageName, launcher.activityInfo.name).flattenToShortString())
                    }.distinctBy { it.component }.sortedBy { it.component })
            }.filter { app ->
                term.isEmpty() || app.name.contains(term, ignoreCase = true) || app.packageName.contains(term, ignoreCase = true) ||
                    app.launchers.any { it.name.contains(term, ignoreCase = true) }
            }.sortedWith(compareBy<App> { it.name.lowercase(Locale.ROOT) }.thenBy { it.packageName })
            JSONObject().put("apps", JSONArray(apps.map { app ->
                JSONObject().put("name", app.name).put("package", app.packageName)
                    .put("launchers", JSONArray(app.launchers.map { launcher ->
                        JSONObject().put("name", launcher.name).put("component", launcher.component)
                    }))
            }))
        }
}
