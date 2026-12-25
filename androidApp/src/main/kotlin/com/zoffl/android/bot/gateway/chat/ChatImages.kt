package com.zoffl.android.bot.gateway.chat

import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.graphics.scale
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.withContext

data class ChatImage(val path: String, val mimeType: String)

class StoredChatImages(private val context: Context, private val dispatchers: AppDispatchers) {
    private class DecodeState(var mimeType: String = "", var animated: Boolean = false, var oversized: Boolean = false)

    private enum class PngChunkStatus { Animated, Stop, Continue }

    suspend fun import(sessionId: String, uri: Uri): Result<ChatImage, String> = withContext(dispatchers.io) {
        importBlocking(sessionId, uri)
    }

    private fun importBlocking(sessionId: String, uri: Uri): Result<ChatImage, String> {
        if (!sessionId.matches(SESSION_ID)) return Result.Failure(context.getString(R.string.chat_images_error_invalid_conversation))
        return captureResult(::importError) {
            importFromUri(sessionId, uri)
        }.getOrElse { Result.Failure(it) }
    }

    private fun importFromUri(sessionId: String, uri: Uri): Result<ChatImage, String> {
        val intermediate = File.createTempFile("image-import-", ".tmp", context.cacheDir)
        return try {
            val copied = copyUriToFile(uri, intermediate)
            if (copied is Result.Failure) return copied
            importFile(sessionId, intermediate)
        } finally {
            intermediate.delete()
        }
    }

    private fun copyUriToFile(uri: Uri, target: File): Result<Unit, String> =
        context.contentResolver.openInputStream(uri).use { input ->
            if (input == null) return Result.Failure(context.getString(R.string.chat_images_error_open))
            target.outputStream().use { input.copyTo(it) }
            Result.Success(Unit)
        }

    private fun importFile(sessionId: String, source: File): Result<ChatImage, String> {
        if (!sessionId.matches(SESSION_ID)) return Result.Failure(context.getString(R.string.chat_images_error_invalid_conversation))
        return captureResult(::importError) {
            decodeAndSave(sessionId, source)
        }.getOrElse { Result.Failure(it) }
    }

    private fun decodeAndSave(sessionId: String, source: File): Result<ChatImage, String> {
        val animatedCheck = hasAnimatedPng(source)
        if (animatedCheck is Result.Failure) return animatedCheck
        val state = DecodeState(animated = (animatedCheck as Result.Success).value)
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
            configureDecoder(decoder, info, state)
        }
        return try {
            persistDecodedBitmap(sessionId, source, bitmap, state)
        } finally {
            bitmap.recycle()
        }
    }

    private fun configureDecoder(decoder: ImageDecoder, info: ImageDecoder.ImageInfo, state: DecodeState) {
        state.mimeType = info.mimeType
        state.animated = state.animated || info.isAnimated
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        applyDecoderTargetSize(decoder, info.size.width, info.size.height, state)
    }

    private fun applyDecoderTargetSize(decoder: ImageDecoder, width: Int, height: Int, state: DecodeState) {
        if (state.animated) {
            decoder.setTargetSize(1, 1)
            return
        }
        if (shouldDownscaleJpeg(state.mimeType, width, height)) {
            val longest = maxOf(width, height)
            decoder.setTargetSize(scaledEdge(width, longest), scaledEdge(height, longest))
        } else if (width.toLong() * height > MAX_DECODE_PIXELS) {
            state.oversized = true
            decoder.setTargetSize(1, 1)
        }
    }

    private fun shouldDownscaleJpeg(mimeType: String, width: Int, height: Int): Boolean =
        mimeType == "image/jpeg" && maxOf(width, height) > MAX_DIMENSION

    private fun persistDecodedBitmap(
        sessionId: String,
        source: File,
        bitmap: Bitmap,
        state: DecodeState,
    ): Result<ChatImage, String> {
        if (state.oversized) return Result.Failure(context.getString(R.string.chat_images_error_too_large))
        val keepOriginal = shouldKeepOriginal(state, bitmap)
        val (extension, mimeType) = outputFormat(state.mimeType, keepOriginal)
        val pending = File.createTempFile("image-encode-", ".tmp", context.cacheDir)
        return try {
            val prepared = preparePendingImage(source, bitmap, keepOriginal, pending)
            if (prepared is Result.Failure) return prepared
            saveBlocking(sessionId, pending, extension, mimeType)
        } finally {
            pending.delete()
        }
    }

    private fun shouldKeepOriginal(state: DecodeState, bitmap: Bitmap): Boolean =
        state.animated || hasTransparency(bitmap)

    private fun outputFormat(mimeType: String, keepOriginal: Boolean): Pair<String, String> {
        if (!keepOriginal) return "jpg" to "image/jpeg"
        return (MIME_EXTENSIONS[mimeType] ?: "img") to mimeType
    }

    private fun preparePendingImage(
        source: File,
        bitmap: Bitmap,
        keepOriginal: Boolean,
        pending: File,
    ): Result<Unit, String> {
        if (keepOriginal) {
            source.copyTo(pending, overwrite = true)
            return Result.Success(Unit)
        }
        return encodeJpeg(bitmap, pending)
    }

    private fun encodeJpeg(bitmap: Bitmap, pending: File): Result<Unit, String> {
        val scaled = scaleBitmapIfNeeded(bitmap)
        return try {
            val compressed = pending.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            if (compressed) Result.Success(Unit) else Result.Failure(context.getString(R.string.chat_images_error_encode))
        } finally {
            recycleIfDistinct(scaled, bitmap)
        }
    }

    private fun scaleBitmapIfNeeded(bitmap: Bitmap): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= MAX_DIMENSION) return bitmap
        return bitmap.scale(scaledEdge(bitmap.width, longest), scaledEdge(bitmap.height, longest))
    }

    private fun recycleIfDistinct(scaled: Bitmap, original: Bitmap) {
        if (scaled !== original) scaled.recycle()
    }

    private fun importError(error: Exception): String = error.message ?: context.getString(R.string.chat_images_error_import)

    suspend fun save(sessionId: String, pending: File, extension: String, mimeType: String): Result<ChatImage, String> =
        withContext(dispatchers.io) { saveBlocking(sessionId, pending, extension, mimeType) }

    private fun saveBlocking(sessionId: String, pending: File, extension: String, mimeType: String): Result<ChatImage, String> {
        if (!sessionId.matches(SESSION_ID)) return Result.Failure(context.getString(R.string.chat_images_error_invalid_conversation))
        return captureResult(::saveError) {
            writeAttachmentFile(sessionId, pending, extension, mimeType)
        }.getOrElse { Result.Failure(it) }
    }

    private fun saveError(error: Exception): String = error.message ?: context.getString(R.string.chat_images_error_save)

    private fun writeAttachmentFile(
        sessionId: String,
        pending: File,
        extension: String,
        mimeType: String,
    ): Result<ChatImage, String> {
        val directory = ensureAttachmentsDirectory(sessionId) ?: return Result.Failure(context.getString(R.string.chat_images_error_save))
        val filename = sha256Hex(pending) + ".$extension"
        val output = File(directory, filename)
        if (!ensureOutputFile(pending, output)) return Result.Failure(context.getString(R.string.chat_images_error_save))
        return Result.Success(ChatImage("/sessions/$sessionId/attachments/$filename", mimeType))
    }

    private fun ensureAttachmentsDirectory(sessionId: String): File? {
        val directory = File(context.filesDir, "linux/data/sessions/$sessionId/attachments")
        if (directory.isDirectory || directory.mkdirs()) return directory
        return null
    }

    private fun ensureOutputFile(pending: File, output: File): Boolean =
        output.isFile || pending.renameTo(output)

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> feedDigest(input, digest) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun feedDigest(input: InputStream, digest: MessageDigest) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var count = input.read(buffer)
        while (count != -1) {
            digest.update(buffer, 0, count)
            count = input.read(buffer)
        }
    }

    suspend fun resolveFile(image: ChatImage): Result<File, String> = withContext(dispatchers.io) {
        resolveFileBlocking(image)
    }

    private fun resolveFileBlocking(image: ChatImage): Result<File, String> {
        if (image.path.startsWith("/run-images/")) return resolveRunImage(image.path)
        if (!image.path.startsWith("/sessions/")) return Result.Failure(context.getString(R.string.chat_images_error_invalid_path))
        return resolveSessionImage(image.path)
    }

    private fun resolveRunImage(path: String): Result<File, String> {
        val name = path.removePrefix("/run-images/")
        if (!name.matches(RUN_IMAGE_HASH)) return Result.Failure(context.getString(R.string.chat_images_error_invalid_path))
        return Result.Success(File(context.cacheDir, "run-images/$name"))
    }

    private fun resolveSessionImage(path: String): Result<File, String> =
        captureResult(::openError) {
            val root = File(context.filesDir, "linux/data/sessions").canonicalFile
            val file = File(root, path.removePrefix("/sessions/")).canonicalFile
            if (!file.path.startsWith(root.path + File.separator)) Result.Failure(context.getString(R.string.chat_images_error_invalid_path))
            else Result.Success(file)
        }.getOrElse { Result.Failure(it) }

    private fun openError(error: Exception): String = error.message ?: context.getString(R.string.chat_images_error_open)

    private fun scaledEdge(edge: Int, longest: Int): Int = (edge * MAX_DIMENSION.toLong() / longest).toInt().coerceAtLeast(1)

    private fun hasTransparency(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val pixels = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, 1)
            if (rowHasTransparency(pixels)) return true
        }
        return false
    }

    private fun rowHasTransparency(pixels: IntArray): Boolean {
        for (pixel in pixels) {
            if (Color.alpha(pixel) < 255) return true
        }
        return false
    }

    private fun hasAnimatedPng(file: File): Result<Boolean, String> = captureResult(::readError) {
        file.inputStream().buffered().use(::readAnimatedPngStream)
    }

    private fun readError(error: Exception): String = error.message ?: context.getString(R.string.chat_images_error_read)

    private fun readAnimatedPngStream(input: InputStream): Boolean {
        if (!hasPngHeader(input)) return false
        return scanPngChunks(DataInputStream(input))
    }

    private fun hasPngHeader(input: InputStream): Boolean {
        val header = ByteArray(8)
        return input.read(header) == 8 && header.contentEquals(PNG_SIGNATURE)
    }

    private fun scanPngChunks(data: DataInputStream): Boolean {
        while (data.available() >= 8) {
            val status = readNextPngChunk(data)
            if (status != PngChunkStatus.Continue) return status == PngChunkStatus.Animated
        }
        return false
    }

    private fun readNextPngChunk(data: DataInputStream): PngChunkStatus {
        val length = data.readInt()
        if (length < 0) return PngChunkStatus.Stop
        val type = ByteArray(4)
        data.readFully(type)
        val classified = classifyPngChunk(type)
        if (classified != PngChunkStatus.Continue) return classified
        return if (skipChunkBytes(data, length.toLong() + 4)) PngChunkStatus.Continue else PngChunkStatus.Stop
    }

    private fun classifyPngChunk(type: ByteArray): PngChunkStatus {
        if (type.contentEquals(ACTL_CHUNK)) return PngChunkStatus.Animated
        if (type.contentEquals(IDAT_CHUNK) || type.contentEquals(IEND_CHUNK)) return PngChunkStatus.Stop
        return PngChunkStatus.Continue
    }

    private fun skipChunkBytes(data: DataInputStream, count: Long): Boolean {
        var remaining = count
        while (remaining > 0) {
            val skipped = data.skip(remaining)
            if (skipped <= 0) return false
            remaining -= skipped
        }
        return true
    }

    private companion object {
        const val MAX_DIMENSION = 1536
        const val MAX_DECODE_PIXELS = 16_777_216L
        val SESSION_ID = Regex("[A-Za-z0-9_-]+")
        val RUN_IMAGE_HASH = Regex("[0-9a-f]{64}")
        val PNG_SIGNATURE = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        val ACTL_CHUNK = byteArrayOf(97, 99, 84, 76)
        val IDAT_CHUNK = byteArrayOf(73, 68, 65, 84)
        val IEND_CHUNK = byteArrayOf(73, 69, 78, 68)
        val MIME_EXTENSIONS = mapOf(
            "image/png" to "png",
            "image/gif" to "gif",
            "image/webp" to "webp",
            "image/heif" to "heic",
            "image/heic" to "heic",
            "image/avif" to "avif",
        )
    }
}
