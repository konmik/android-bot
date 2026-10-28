package com.zoffl.mybot.chat

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ChatImagePreviews(private val attachments: ChatAttachmentStore) {
    suspend fun fullSize(image: ChatImage): Bitmap = withContext(Dispatchers.IO) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(attachments.file(image))) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }

    suspend fun preview(image: ChatImage): Bitmap = withContext(Dispatchers.IO) {
        synchronized(previews) { previews.get(image.path) } ?: run {
            val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(attachments.file(image))) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > 512) decoder.setTargetSize((info.size.width * 512L / longest).toInt().coerceAtLeast(1), (info.size.height * 512L / longest).toInt().coerceAtLeast(1))
            }
            synchronized(previews) {
                previews.get(image.path)?.also { decoded.recycle() } ?: decoded.also { previews.put(image.path, it) }
            }
        }
    }

    private val previews = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
}
