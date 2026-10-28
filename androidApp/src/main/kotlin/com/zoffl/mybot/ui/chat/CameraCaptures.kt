package com.zoffl.mybot.ui.chat

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

internal class CameraCaptures(private val context: Context) {
    fun create(): Pair<File, Uri> {
        val file = File.createTempFile("camera-", ".jpg", context.cacheDir)
        try {
            return file to FileProvider.getUriForFile(context, "${context.packageName}.images", file)
        } catch (failure: Exception) {
            file.delete()
            throw failure
        }
    }
}
