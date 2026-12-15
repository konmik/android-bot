package com.zoffl.mybot.gateway.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.graphics.scale
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

data class ChatImage(val path: String, val mimeType: String)

class StoredChatImages(private val context: Context, private val ioDispatcher: CoroutineDispatcher) {
    suspend fun import(sessionId: String, uri: Uri): Result<ChatImage, String> = withContext(ioDispatcher) {
        if (!sessionId.matches(SESSION_ID)) return@withContext Result.Failure("Invalid conversation ID.")
        captureResult({ it.message ?: "Could not import the image." }) {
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

    private fun importFile(sessionId: String, source: File): Result<ChatImage, String> {
        if (!sessionId.matches(SESSION_ID)) return Result.Failure("Invalid conversation ID.")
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
                else if (mimeType == "image/jpeg" && longest > MAX_DIMENSION) {
                    decoder.setTargetSize(scaledEdge(info.size.width, longest), scaledEdge(info.size.height, longest))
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
                        val scaled = if (longest > MAX_DIMENSION) bitmap.scale(scaledEdge(bitmap.width, longest), scaledEdge(bitmap.height, longest)) else bitmap
                        try {
                            pending.outputStream().use { if (!scaled.compress(Bitmap.CompressFormat.JPEG, 90, it)) return Result.Failure("Could not encode the image.") }
                        } finally {
                            if (scaled !== bitmap) scaled.recycle()
                        }
                        mimeType = "image/jpeg"
                    }
                    saveBlocking(sessionId, pending, extension, mimeType).getOrElse { return Result.Failure(it) }
                } finally {
                    pending.delete()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    suspend fun save(sessionId: String, pending: File, extension: String, mimeType: String): Result<ChatImage, String> =
        withContext(ioDispatcher) { saveBlocking(sessionId, pending, extension, mimeType) }

    private fun saveBlocking(sessionId: String, pending: File, extension: String, mimeType: String): Result<ChatImage, String> {
        if (!sessionId.matches(SESSION_ID)) return Result.Failure("Invalid conversation ID.")
        return captureResult({ it.message ?: "Could not save the image." }) {
            val directory = File(context.filesDir, "linux/data/sessions/$sessionId/attachments")
            if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not save the image.")
            val digest = MessageDigest.getInstance("SHA-256")
            pending.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var count = input.read(buffer)
                while (count != -1) { digest.update(buffer, 0, count); count = input.read(buffer) }
            }
            val filename = digest.digest().joinToString("") { "%02x".format(it) } + ".$extension"
            val output = File(directory, filename)
            if (!output.isFile && !pending.renameTo(output)) return Result.Failure("Could not save the image.")
            ChatImage("/sessions/$sessionId/attachments/$filename", mimeType)
        }
    }

    suspend fun resolveFile(image: ChatImage): Result<File, String> = withContext(ioDispatcher) {
        if (image.path.startsWith("/run-images/")) {
            val name = image.path.removePrefix("/run-images/")
            if (!name.matches(RUN_IMAGE_HASH)) return@withContext Result.Failure("Invalid image path.")
            return@withContext Result.Success(File(context.cacheDir, "run-images/$name"))
        }
        if (!image.path.startsWith("/sessions/")) return@withContext Result.Failure("Invalid image path.")
        captureResult({ it.message ?: "Could not open the image." }) {
            val root = File(context.filesDir, "linux/data/sessions").canonicalFile
            val file = File(root, image.path.removePrefix("/sessions/")).canonicalFile
            if (!file.path.startsWith(root.path + File.separator)) return@withContext Result.Failure("Invalid image path.")
            file
        }
    }

    private fun scaledEdge(edge: Int, longest: Int): Int = (edge * MAX_DIMENSION.toLong() / longest).toInt().coerceAtLeast(1)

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
        const val MAX_DIMENSION = 1536
        const val MAX_DECODE_PIXELS = 16_777_216L
        val SESSION_ID = Regex("[A-Za-z0-9_-]+")
        val RUN_IMAGE_HASH = Regex("[0-9a-f]{64}")
    }
}
