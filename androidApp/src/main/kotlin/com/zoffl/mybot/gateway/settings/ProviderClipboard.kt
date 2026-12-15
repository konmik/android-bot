package com.zoffl.mybot.gateway.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import kotlinx.coroutines.withContext

class AndroidBrowserLauncher(private val context: Context, private val dispatchers: AppDispatchers) {
    suspend fun openBrowser(url: String): Result<Unit, String> = withContext(dispatchers.mainImmediate) {
        captureResult("Could not open the browser.") {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

class AndroidClipboard(private val context: Context, private val dispatchers: AppDispatchers) {
    suspend fun copy(text: String): Result<Unit, String> = withContext(dispatchers.mainImmediate) {
        captureResult("Could not copy to the clipboard.") {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("plain text", text))
        }
    }
}
