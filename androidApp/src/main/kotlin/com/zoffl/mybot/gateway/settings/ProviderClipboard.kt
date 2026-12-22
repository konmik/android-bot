package com.zoffl.mybot.gateway.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import com.zoffl.mybot.R
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import kotlinx.coroutines.withContext

class AndroidBrowserLauncher(private val context: Context, private val dispatchers: AppDispatchers) {
    suspend fun openBrowser(url: String): Result<Unit, String> = withContext(dispatchers.mainImmediate) {
        captureResult({ context.getString(R.string.provider_auth_open_browser_error) }) {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

class AndroidClipboard(private val context: Context, private val dispatchers: AppDispatchers) {
    suspend fun copy(text: String): Result<Unit, String> = withContext(dispatchers.mainImmediate) {
        captureResult({ context.getString(R.string.clipboard_copy_error) }) {
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.clipboard_label_plain_text), text))
        }
    }
}
