package com.zoffl.mybot.gateway.chat

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.graphics.scale
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import com.zoffl.mybot.stateful.chat.ChatImage

interface ChatImages {
    suspend fun import(sessionId: String, uri: Uri): Result<ChatImage, String>
    fun importFile(sessionId: String, source: File): Result<ChatImage, String>
}

class StoredChatImages(private val context: Context, private val attachments: ChatAttachmentStore = ChatAttachmentStore(context), private val ioDispatcher: CoroutineDispatcher) : ChatImages {
    override suspend fun import(sessionId: String, uri: Uri): Result<ChatImage, String> = withContext(ioDispatcher) {
        captureResult({ it.message ?: "Could not import the image." }) {
        if (!sessionId.matches(Regex("[A-Za-z0-9_-]+"))) return@withContext Result.Failure("Invalid conversation ID.")
        val intermediate = File.createTempFile("image-import-", ".tmp", context.cacheDir)
        try {
            context.contentResolver.openInputStream(uri).use { input ->
                if (input == null) return@withContext Result.Failure("Could not open the image.")
                intermediate.outputStream().use { input.copyTo(it) }
            }
            importFile(sessionId, intermediate).getOrElse { return@withContext Result.Failure(it) }
        } finally {
            intermediate.delete()
        }
        }
    }

    override fun importFile(sessionId: String, source: File): Result<ChatImage, String> {
        if (!sessionId.matches(Regex("[A-Za-z0-9_-]+"))) return Result.Failure("Invalid conversation ID.")
        return captureResult({ it.message ?: "Could not import the image." }) {
        var mimeType = ""
        var animated = hasAnimatedPng(source).getOrElse { return Result.Failure(it) }
        var oversized = false
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
            mimeType = info.mimeType
            animated = animated || info.isAnimated
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (animated) decoder.setTargetSize(1, 1)
            else if (mimeType == "image/jpeg" && longest > 1536) {
                decoder.setTargetSize((info.size.width * 1536L / longest).toInt().coerceAtLeast(1), (info.size.height * 1536L / longest).toInt().coerceAtLeast(1))
            } else if (info.size.width.toLong() * info.size.height > MAX_DECODE_PIXELS) {
                oversized = true
                decoder.setTargetSize(1, 1)
            }
        }
        try {
            if (oversized) return Result.Failure("The image is too large to import.")
            val keepOriginal = animated || hasTransparency(bitmap)
            val extension = if (keepOriginal) when (mimeType) {
                "image/png" -> "png"
                "image/gif" -> "gif"
                "image/webp" -> "webp"
                "image/heif", "image/heic" -> "heic"
                "image/avif" -> "avif"
                else -> "img"
            } else "jpg"
            val pending = File.createTempFile("image-encode-", ".tmp", context.cacheDir)
            try {
                if (keepOriginal) source.copyTo(pending, overwrite = true)
                else {
                    val longest = maxOf(bitmap.width, bitmap.height)
                    val scaled = if (longest > 1536) bitmap.scale((bitmap.width * 1536L / longest).toInt().coerceAtLeast(1), (bitmap.height * 1536L / longest).toInt().coerceAtLeast(1)) else bitmap
                    try {
                        pending.outputStream().use { if (!scaled.compress(Bitmap.CompressFormat.JPEG, 90, it)) return Result.Failure("Could not encode the image.") }
                    } finally {
                        if (scaled !== bitmap) scaled.recycle()
                    }
                    mimeType = "image/jpeg"
                }
                attachments.save(sessionId, pending, extension, mimeType).getOrElse { return Result.Failure(it) }
            } finally {
                pending.delete()
            }
        } finally {
            bitmap.recycle()
        }
        }
    }

    private fun hasTransparency(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val pixels = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, 1)
            if (pixels.any { Color.alpha(it) < 255 }) return true
        }
        return false
    }

    private fun hasAnimatedPng(file: File): Result<Boolean, String> = captureResult({ it.message ?: "Could not read the image." }) {
        file.inputStream().buffered().use { input ->
        val header = ByteArray(8)
        if (input.read(header) != 8 || !header.contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))) return@use false
        val data = DataInputStream(input)
        while (data.available() >= 8) {
            val length = data.readInt()
            if (length < 0) return@use false
            val type = ByteArray(4)
            data.readFully(type)
            if (type.contentEquals(byteArrayOf(97, 99, 84, 76))) return@use true
            if (type.contentEquals(byteArrayOf(73, 68, 65, 84)) || type.contentEquals(byteArrayOf(73, 69, 78, 68))) return@use false
            var remaining = length.toLong() + 4
            while (remaining > 0) {
                val skipped = data.skip(remaining)
                if (skipped <= 0) return@use false
                remaining -= skipped
            }
        }
        false
        }
    }

    private companion object {
        const val MAX_DECODE_PIXELS = 16_777_216L
    }
}
