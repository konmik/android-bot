package com.zoffl.mybot.gateway.monitor

import com.zoffl.mybot.util.AppDispatchers
import android.app.Application
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import kotlinx.coroutines.withContext

class AndroidAppVersion(private val app: Application, private val dispatchers: AppDispatchers) {
    suspend fun read(): Result<String, String> = withContext(dispatchers.io) {
        captureResult("Could not read the app version.") {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        }
    }
}
