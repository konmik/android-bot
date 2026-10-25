package com.zoffl.mybot.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ChatImages(private val context: Context) {
    suspend fun import(sessionId: String, uri: Uri): ChatImage = withContext(Dispatchers.IO) {
        require(sessionId.matches(Regex("[A-Za-z0-9_-]+")))
        val intermediate = File.createTempFile("image-import-", ".tmp", context.cacheDir)
        try {
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Could not open the image." }
                intermediate.outputStream().use { input.copyTo(it) }
            }
            importFile(sessionId, intermediate)
        } finally {
            intermediate.delete()
        }
    }

    internal fun importFile(sessionId: String, source: File): ChatImage {
        require(sessionId.matches(Regex("[A-Za-z0-9_-]+")))
        var mimeType = ""
        var animated = hasAnimatedPng(source)
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
            mimeType = info.mimeType
            animated = animated || info.isAnimated
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (animated) decoder.setTargetSize(1, 1)
            else if (mimeType == "image/jpeg" && longest > 1536) {
                decoder.setTargetSize((info.size.width * 1536L / longest).toInt().coerceAtLeast(1), (info.size.height * 1536L / longest).toInt().coerceAtLeast(1))
            }
        }
        try {
            val keepOriginal = animated || hasTransparency(bitmap)
            val extension = if (keepOriginal) when (mimeType) {
                "image/png" -> "png"
                "image/gif" -> "gif"
                "image/webp" -> "webp"
                "image/heif", "image/heic" -> "heic"
                "image/avif" -> "avif"
                else -> "img"
            } else "jpg"
            val directory = File(context.filesDir, "linux/data/sessions/$sessionId/attachments").apply { check(isDirectory || mkdirs()) }
            val pending = File.createTempFile("image-encode-", ".tmp", context.cacheDir)
            try {
                if (keepOriginal) source.copyTo(pending, overwrite = true)
                else {
                    val decoded = bitmap
                    val longest = maxOf(decoded.width, decoded.height)
                    val scaled = if (longest > 1536) Bitmap.createScaledBitmap(decoded, (decoded.width * 1536L / longest).toInt().coerceAtLeast(1), (decoded.height * 1536L / longest).toInt().coerceAtLeast(1), true) else decoded
                    try {
                        pending.outputStream().use { check(scaled.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                    } finally {
                        if (scaled !== decoded) scaled.recycle()
                    }
                    mimeType = "image/jpeg"
                }
                val digest = MessageDigest.getInstance("SHA-256")
                pending.inputStream().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var count = input.read(buffer)
                    while (count != -1) {
                        digest.update(buffer, 0, count)
                        count = input.read(buffer)
                    }
                }
                val filename = digest.digest().joinToString("") { "%02x".format(it) } + ".$extension"
                val output = File(directory, filename)
                if (!output.isFile) check(pending.renameTo(output)) { "Could not save the image." }
                return ChatImage("/sessions/$sessionId/attachments/$filename", mimeType)
            } finally {
                pending.delete()
            }
        } finally {
            bitmap.recycle()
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

    private fun hasAnimatedPng(file: File): Boolean = file.inputStream().buffered().use { input ->
        val header = ByteArray(8)
        if (input.read(header) != 8 || !header.contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))) return@use false
        val data = java.io.DataInputStream(input)
        while (data.available() >= 8) {
            val length = runCatching { data.readInt() }.getOrNull() ?: return@use false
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

    fun file(image: ChatImage): File {
        if (image.path.startsWith("/run-images/")) {
            val name = image.path.removePrefix("/run-images/")
            require(name.matches(Regex("[0-9a-f]{64}")))
            return File(context.cacheDir, "run-images/$name")
        }
        require(image.path.startsWith("/sessions/"))
        val root = File(context.filesDir, "linux/data/sessions").canonicalFile
        val file = File(root, image.path.removePrefix("/sessions/")).canonicalFile
        require(file.path.startsWith(root.path + File.separator))
        return file
    }

    suspend fun preview(image: ChatImage): Bitmap = withContext(Dispatchers.IO) {
        synchronized(previews) { previews.get(image.path) } ?: run {
            val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file(image))) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > 512) decoder.setTargetSize((info.size.width * 512L / longest).toInt().coerceAtLeast(1), (info.size.height * 512L / longest).toInt().coerceAtLeast(1))
            }
            synchronized(previews) {
                previews.get(image.path)?.also { decoded.recycle() } ?: decoded.also { previews.put(image.path, it) }
            }
        }
    }

    companion object {
        private val previews = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
        }
    }
}
