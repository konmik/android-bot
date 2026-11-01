package com.zoffl.mybot.ui.settings.providerauth

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri

interface ProviderInteraction {
    fun openBrowser(url: String): Result<Unit, String>
    suspend fun copy(text: String): Result<Unit, String>
}

class AndroidProviderInteraction(private val context: Context) : ProviderInteraction {
    override fun openBrowser(url: String): Result<Unit, String> = captureResult("Could not open the browser.") {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override suspend fun copy(text: String): Result<Unit, String> = captureResult("Could not copy to the clipboard.") {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("plain text", text))
    }
}
