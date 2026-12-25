package com.zoffl.android.bot.gateway.monitor

import com.zoffl.android.bot.util.AppDispatchers
import android.app.Application
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import kotlinx.coroutines.withContext

class AndroidAppVersion(private val app: Application, private val dispatchers: AppDispatchers) {
    suspend fun read(): Result<String, String> = withContext(dispatchers.io) {
        captureResult("Could not read the app version.") {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        }
    }
}
