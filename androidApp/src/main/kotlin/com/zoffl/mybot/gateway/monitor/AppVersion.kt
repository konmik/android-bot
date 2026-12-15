package com.zoffl.mybot.gateway.monitor

import android.app.Application
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

class AndroidAppVersion(private val app: Application, private val ioDispatcher: CoroutineDispatcher) {
    suspend fun read(): Result<String, String> = withContext(ioDispatcher) {
        captureResult("Could not read the app version.") {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        }
    }
}
