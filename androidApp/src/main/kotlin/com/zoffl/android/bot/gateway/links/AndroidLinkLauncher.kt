package com.zoffl.android.bot.gateway.links

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import kotlinx.coroutines.withContext

sealed interface LinkOpenError {
    data object BrowserUnavailable : LinkOpenError
    data object AppUnavailable : LinkOpenError
}

class AndroidLinkLauncher(private val context: Context, private val dispatchers: AppDispatchers) {
    suspend fun openBrowser(url: String): Result<Unit, LinkOpenError> =
        launchIntent(browserIntent(url.toUri()), LinkOpenError.BrowserUnavailable)

    suspend fun openLink(url: String): Result<Unit, LinkOpenError> {
        val uri = url.toUri()
        return if (isWebUri(uri)) launchIntent(browserIntent(uri), LinkOpenError.BrowserUnavailable)
        else launchIntent(appIntent(uri), LinkOpenError.AppUnavailable)
    }

    private suspend fun launchIntent(intent: Intent, error: LinkOpenError): Result<Unit, LinkOpenError> =
        withContext(dispatchers.mainImmediate) {
            captureResult({ error }) { context.startActivity(intent) }
        }

    private fun browserIntent(uri: Uri): Intent = Intent(Intent.ACTION_VIEW, uri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .addCategory(Intent.CATEGORY_BROWSABLE)
        .apply {
            selector = Intent(Intent.ACTION_VIEW, DEFAULT_BROWSER_SELECTOR_URI.toUri())
                .addCategory(Intent.CATEGORY_BROWSABLE)
        }

    private fun appIntent(uri: Uri): Intent =
        Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun isWebUri(uri: Uri): Boolean =
        uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)

    private companion object {
        const val DEFAULT_BROWSER_SELECTOR_URI = "https://"
    }
}
