package com.zoffl.mybot.gateway.chat

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

data class PreparedCameraCapture(val path: String, val uri: Uri)

class CameraCaptures(private val context: Context) {
    fun create(): Result<PreparedCameraCapture, String> {
        val file = captureResult("Could not open the camera.") { File.createTempFile("camera-", ".jpg", context.cacheDir) }
            .getOrElse { return Result.Failure(it) }
        val uri = captureResult("Could not open the camera.") { FileProvider.getUriForFile(context, "${context.packageName}.images", file) }
            .getOrElse { discard(file.absolutePath); return Result.Failure(it) }
        return Result.Success(PreparedCameraCapture(file.absolutePath, uri))
    }

    fun capturedImage(path: String): Uri = Uri.fromFile(File(path))

    fun discard(path: String) {
        File(path).delete()
    }
}
