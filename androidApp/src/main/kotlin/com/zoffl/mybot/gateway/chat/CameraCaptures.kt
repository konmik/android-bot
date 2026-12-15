package com.zoffl.mybot.gateway.chat

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

data class PreparedCameraCapture(val id: String, val uri: Uri)

class CameraCaptures(private val context: Context, private val ioDispatcher: CoroutineDispatcher) {
    suspend fun create(): Result<PreparedCameraCapture, String> = withContext(ioDispatcher) {
        val file = captureResult("Could not open the camera.") { File.createTempFile("camera-", ".jpg", context.cacheDir) }
            .getOrElse { return@withContext Result.Failure(it) }
        val uri = captureResult("Could not open the camera.") { FileProvider.getUriForFile(context, "${context.packageName}.images", file) }
            .getOrElse { captureResult({}) { file.delete() }.handleFailure { }; return@withContext Result.Failure(it) }
        Result.Success(PreparedCameraCapture(file.name, uri))
    }

    fun capturedImage(id: String): Uri = Uri.fromFile(File(context.cacheDir, id))

    suspend fun discard(id: String): Result<Unit, String> = withContext(ioDispatcher) {
        captureResult("Could not discard the camera photo.") {
            val file = File(context.cacheDir, id)
            if (file.parentFile == context.cacheDir && file.exists()) file.delete()
            Unit
        }
    }
}
