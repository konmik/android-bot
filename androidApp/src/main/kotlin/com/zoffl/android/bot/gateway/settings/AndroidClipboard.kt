package com.zoffl.android.bot.gateway.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import kotlinx.coroutines.withContext

class AndroidClipboard(private val context: Context, private val dispatchers: AppDispatchers) {
    @Suppress("UsePropertyAccessSyntax")
    suspend fun copy(text: String): Result<Unit, String> = withContext(dispatchers.mainImmediate) {
        captureResult({ context.getString(R.string.clipboard_copy_error) }) {
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.clipboard_label_plain_text), text))
        }
    }
}
