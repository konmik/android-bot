package com.zoffl.mybot.gateway.chat

import android.content.Context
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import java.io.File
import java.security.MessageDigest
import com.zoffl.mybot.stateful.chat.ChatImage

class ChatAttachmentStore(private val context: Context) {
    fun save(sessionId: String, pending: File, extension: String, mimeType: String): Result<ChatImage, String> {
        if (!sessionId.matches(Regex("[A-Za-z0-9_-]+"))) return Result.Failure("Invalid conversation ID.")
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

    fun file(image: ChatImage): Result<File, String> {
        if (image.path.startsWith("/run-images/")) {
            val name = image.path.removePrefix("/run-images/")
            if (!name.matches(Regex("[0-9a-f]{64}"))) return Result.Failure("Invalid image path.")
            return Result.Success(File(context.cacheDir, "run-images/$name"))
        }
        if (!image.path.startsWith("/sessions/")) return Result.Failure("Invalid image path.")
        return captureResult({ it.message ?: "Could not open the image." }) {
            val root = File(context.filesDir, "linux/data/sessions").canonicalFile
            val file = File(root, image.path.removePrefix("/sessions/")).canonicalFile
            if (!file.path.startsWith(root.path + File.separator)) return Result.Failure("Invalid image path.")
            file
        }
    }
}
