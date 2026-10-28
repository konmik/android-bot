package com.zoffl.mybot.chat

import android.content.Context
import java.io.File
import java.security.MessageDigest

class ChatAttachmentStore(private val context: Context) {
    internal fun save(sessionId: String, pending: File, extension: String, mimeType: String): ChatImage {
        require(sessionId.matches(Regex("[A-Za-z0-9_-]+")))
        val directory = File(context.filesDir, "linux/data/sessions/$sessionId/attachments").apply { check(isDirectory || mkdirs()) }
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

}
