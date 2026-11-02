package com.zoffl.mybot.gateway.settings

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri

class AndroidProviderInteraction(private val context: Context) {
    fun openBrowser(url: String): Result<Unit, String> = captureResult("Could not open the browser.") {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    suspend fun copy(text: String): Result<Unit, String> = captureResult("Could not copy to the clipboard.") {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("plain text", text))
    }
}
