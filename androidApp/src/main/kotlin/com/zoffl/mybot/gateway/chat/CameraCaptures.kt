package com.zoffl.mybot.gateway.chat

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PreparedCameraCapture(val id: String, val uri: Uri)

class CameraCaptures(private val context: Context, private val dispatchers: AppDispatchers) {
    private val cleanupScope = CoroutineScope(SupervisorJob() + dispatchers.io)

    suspend fun create(): Result<PreparedCameraCapture, String> {
        var created: File? = null
        return try {
            withContext(dispatchers.io) {
                val file = captureResult("Could not open the camera.") { File.createTempFile("camera-", ".jpg", context.cacheDir) }
                    .getOrElse { return@withContext Result.Failure(it) }
                created = file
                val uri = captureResult("Could not open the camera.") { FileProvider.getUriForFile(context, "${context.packageName}.images", file) }
                    .getOrElse {
                        captureResult({}) { file.delete() }.handleFailure { }
                        created = null
                        return@withContext Result.Failure(it)
                    }
                Result.Success(PreparedCameraCapture(file.name, uri))
            }
        } catch (cancelled: CancellationException) {
            created?.let { file ->
                withContext(NonCancellable + dispatchers.io) {
                    captureResult({}) { if (file.exists()) file.delete() }.handleFailure { }
                }
            }
            throw cancelled
        }
    }

    fun capturedImage(id: String): Uri = Uri.fromFile(File(context.cacheDir, id))

    suspend fun discard(id: String): Result<Unit, String> = withContext(NonCancellable + dispatchers.io) {
        captureResult("Could not discard the camera photo.") {
            val file = File(context.cacheDir, id)
            if (file.parentFile == context.cacheDir && file.exists()) file.delete()
            Unit
        }
    }

    fun release(id: String) {
        cleanupScope.launch { discard(id) }
    }
}
