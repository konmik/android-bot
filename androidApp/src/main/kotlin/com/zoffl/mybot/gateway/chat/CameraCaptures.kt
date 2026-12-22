package com.zoffl.mybot.gateway.chat

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.zoffl.mybot.R
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

data class PreparedCameraCapture(val id: String, val uri: Uri)

class CameraCaptures(private val context: Context, private val dispatchers: AppDispatchers) {
    suspend fun create(): Result<PreparedCameraCapture, String> = withContext(dispatchers.io) {
        context.cacheDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("camera-") && it.name.endsWith(".jpg") }
            .forEach { captureResult({}) { it.delete() }.handleFailure { } }
        val file = captureResult({ context.getString(R.string.chat_error_open_camera) }) { File.createTempFile("camera-", ".jpg", context.cacheDir) }
            .getOrElse { return@withContext Result.Failure(it) }
        val uri = captureResult({ context.getString(R.string.chat_error_open_camera) }) { FileProvider.getUriForFile(context, "${context.packageName}.images", file) }
            .getOrElse { captureResult({}) { file.delete() }.handleFailure { }; return@withContext Result.Failure(it) }
        Result.Success(PreparedCameraCapture(file.name, uri))
    }

    fun capturedImage(id: String): Uri = Uri.fromFile(File(context.cacheDir, id))

    suspend fun discard(id: String): Result<Unit, String> = withContext(NonCancellable + dispatchers.io) {
        captureResult("Could not discard the camera photo.") {
            val file = File(context.cacheDir, id)
            if (file.parentFile == context.cacheDir && file.exists()) file.delete()
            Unit
        }
    }
}
