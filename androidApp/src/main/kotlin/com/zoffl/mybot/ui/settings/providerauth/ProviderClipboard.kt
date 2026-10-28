package com.zoffl.mybot.ui.settings.providerauth

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri

internal interface ProviderInteraction {
    fun openBrowser(url: String)
    suspend fun copy(text: String)
}

internal class AndroidProviderInteraction(private val context: Context) : ProviderInteraction {
    override fun openBrowser(url: String) {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override suspend fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("plain text", text))
    }
}
