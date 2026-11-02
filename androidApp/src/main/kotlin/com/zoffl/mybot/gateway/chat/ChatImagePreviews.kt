package com.zoffl.mybot.gateway.chat

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import com.zoffl.mybot.stateful.chat.ChatImage

interface ChatImagePreviews {
    suspend fun fullSize(image: ChatImage): Result<Bitmap, String>
    suspend fun preview(image: ChatImage): Result<Bitmap, String>
}

class CachedChatImagePreviews(private val attachments: ChatAttachmentStore, private val ioDispatcher: CoroutineDispatcher) : ChatImagePreviews {
    private val previewDispatcher = ioDispatcher.limitedParallelism(1)
    override suspend fun fullSize(image: ChatImage): Result<Bitmap, String> = withContext(ioDispatcher) {
        captureResult({ it.message ?: "Could not load the image." }) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(attachments.file(image).getOrElse { return@withContext Result.Failure(it) })) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > 1536) decoder.setTargetSize((info.size.width * 1536L / longest).toInt().coerceAtLeast(1), (info.size.height * 1536L / longest).toInt().coerceAtLeast(1))
        }
        }
    }

    override suspend fun preview(image: ChatImage): Result<Bitmap, String> = withContext(previewDispatcher) {
        captureResult({ it.message ?: "Could not load the image preview." }) {
        previews.get(image.path) ?: run {
            val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(attachments.file(image).getOrElse { return@withContext Result.Failure(it) })) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > 512) decoder.setTargetSize((info.size.width * 512L / longest).toInt().coerceAtLeast(1), (info.size.height * 512L / longest).toInt().coerceAtLeast(1))
            }
            previews.put(image.path, decoded)
            decoded
        }
        }
    }

    private val previews = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
}
