package com.zoffl.mybot.schedule

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ScheduledRun
import com.zoffl.mybot.chat.TranscriptPage
import com.zoffl.mybot.runtime.SessionMessage
import com.zoffl.mybot.runtime.chatMessage
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class RunTranscript(private val context: Context) {
    suspend fun read(run: ScheduledRun, before: Long? = null, limit: Int = 50): TranscriptPage = withContext(Dispatchers.IO) {
        require(limit > 0)
        require(UUID.fromString(run.sessionId).toString() == run.sessionId)
        require(run.cwd.startsWith('/') && run.cwd.split('/').none { it == "." || it == ".." })
        val sessions = File(context.filesDir, "linux/data/sessions").canonicalFile
        val bucket = File(sessions, "${run.sessionId}/experimental/durable-sessions/${digest(run.cwd.toByteArray()).take(24)}").canonicalFile
        require(bucket.path.startsWith(sessions.path + File.separator))
        val directory = bucket.listFiles()?.filter {
            it.isDirectory && it.name.matches(Regex("[0-9]{13}-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
        }?.maxByOrNull { it.name } ?: error("This run has no saved transcript yet.")
        val file = File(directory, "session.sqlite").canonicalFile
        require(file.path.startsWith(bucket.path + File.separator))
        check(file.isFile) { "This run has no saved transcript yet." }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY, android.database.DatabaseErrorHandler {
            throw android.database.sqlite.SQLiteException("Saved transcript is corrupt.")
        }).use { database ->
            database.rawQuery("SELECT version FROM durable_schema", null).use {
                check(it.moveToFirst() && it.getInt(0) == 1 && !it.moveToNext()) { "Unsupported saved transcript version." }
            }
            val entries = mutableListOf<List<ChatMessage>>()
            var count = 0
            var oldest: Long? = null
            var hasOlder = false
            val upper = before ?: database.compileStatement("SELECT COALESCE(MAX(id), 0) + 1 FROM entries WHERE conversation_id = 1").use { it.simpleQueryForLong() }
            database.compileStatement("SELECT record FROM entries WHERE conversation_id = 1 AND id = ?").use { entry ->
            database.rawQuery("SELECT id FROM entries WHERE conversation_id = 1 AND id < ? ORDER BY id DESC", arrayOf(upper.toString())).use { cursor ->
                while (cursor.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    if (count >= limit) {
                        hasOlder = true
                        break
                    }
                    oldest = cursor.getLong(0)
                    entry.bindLong(1, requireNotNull(oldest))
                    val record = appJson.parseToJsonElement(entry.simpleQueryForString()).jsonObject
                    val messages = record["model"]?.jsonArray.orEmpty().mapIndexedNotNull { index, raw ->
                        val message = raw.jsonObject.toMutableMap()
                        val content = message["content"]
                        if (content is JsonArray) message["content"] = JsonArray(content.map { block -> image(block.jsonObject) })
                        chatMessage(appJson.decodeFromJsonElement<SessionMessage>(JsonObject(message)))?.copy(id = "${run.id}:entry:$oldest:$index")
                    }
                    entries.add(messages)
                    count += messages.size
                }
            }
            }
            TranscriptPage(entries.asReversed().flatten(), oldest.takeIf { hasOlder })
        }
    }

    private fun image(block: JsonObject): JsonObject {
        if (block["type"]?.jsonPrimitive?.content != "image") return block
        val data = block["data"]?.jsonPrimitive?.content ?: return block
        val bytes = Base64.decode(data, Base64.DEFAULT)
        val name = digest(bytes)
        val directory = File(context.cacheDir, "run-images").apply { check(isDirectory || mkdirs()) }
        val target = File(directory, name)
        if (!target.exists()) {
            val temporary = File.createTempFile("image-", ".tmp", directory)
            try {
                temporary.writeBytes(bytes)
                check(temporary.renameTo(target) || target.isFile) { "Could not prepare saved image." }
            } finally {
                temporary.delete()
            }
        }
        return JsonObject(block - "data" + ("path" to JsonPrimitive("/run-images/$name")))
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
