package com.zoffl.mybot.gateway.chat

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

class CameraCaptures(private val context: Context) {
    fun create(): Result<Pair<File, Uri>, String> {
        val file = captureResult("Could not open the camera.") { File.createTempFile("camera-", ".jpg", context.cacheDir) }
            .getOrElse { return Result.Failure(it) }
        val uri = captureResult("Could not open the camera.") { FileProvider.getUriForFile(context, "${context.packageName}.images", file) }
            .getOrElse { file.delete(); return Result.Failure(it) }
        return Result.Success(file to uri)
    }
}
