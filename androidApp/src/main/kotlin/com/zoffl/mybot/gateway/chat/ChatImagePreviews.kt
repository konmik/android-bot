package com.zoffl.mybot.gateway.chat

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Base64
import android.util.LruCache
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import com.zoffl.mybot.stateful.chat.ChatImage

private const val IMAGE_LOAD_ERROR = "Could not load image."

data class ChatImageRequest(val image: ChatImage, val fullSize: Boolean = false)

sealed interface ChatImagePresentation {
    data object Loading : ChatImagePresentation
    data class Ready(val pngBase64: String) : ChatImagePresentation
    data class Failed(val message: String) : ChatImagePresentation
}

class CachedChatImagePreviews(private val attachments: ChatAttachmentStore, private val ioDispatcher: CoroutineDispatcher) {
    private val previewDispatcher = ioDispatcher.limitedParallelism(1)
    private val previews = object : LruCache<String, ChatImagePresentation.Ready>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ChatImagePresentation.Ready) = value.pngBase64.length * Char.SIZE_BYTES
    }

    suspend fun presentation(request: ChatImageRequest): Result<ChatImagePresentation.Ready, String> =
        withContext(if (request.fullSize) ioDispatcher else previewDispatcher) {
            if (request.fullSize) return@withContext load(request.image, 1536)
            previews.get(request.image.path)?.let { return@withContext Result.Success(it) }
            load(request.image, 512).also { result ->
                if (result is Result.Success) previews.put(request.image.path, result.value)
            }
        }

    private fun load(image: ChatImage, maxDimension: Int): Result<ChatImagePresentation.Ready, String> =
        captureResult(IMAGE_LOAD_ERROR) {
            val file = attachments.file(image).getOrElse { return Result.Failure(IMAGE_LOAD_ERROR) }
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > maxDimension) {
                    decoder.setTargetSize(
                        (info.size.width.toLong() * maxDimension / longest).toInt().coerceAtLeast(1),
                        (info.size.height.toLong() * maxDimension / longest).toInt().coerceAtLeast(1),
                    )
                }
            }
            try {
                val output = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) return Result.Failure(IMAGE_LOAD_ERROR)
                ChatImagePresentation.Ready(Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP))
            } finally {
                bitmap.recycle()
            }
        }
}
