package com.zoffl.mybot.projects

import android.util.AtomicFile
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.util.UUID

internal class FolderSessionIds(sessions: File) {
    private val file = AtomicFile(File(sessions, "folders.json"))
    private val ids = if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
        file.openRead().use { appJson.decodeFromString<Map<String, String>>(it.readBytes().toString(Charsets.UTF_8)).toMutableMap() }
    } else mutableMapOf()

    fun forDirectory(cwd: String): String = ids[cwd] ?: UUID.randomUUID().toString().also {
        ids[cwd] = it
        save()
    }

    fun within(cwd: String): List<String> = ids.filterKeys { it == cwd || it.startsWith("$cwd/") }.values.toList()

    fun removeDirectory(cwd: String) {
        ids.keys.removeAll { it == cwd || it.startsWith("$cwd/") }
        save()
    }

    private fun save() {
        val output = file.startWrite()
        try {
            output.write(appJson.encodeToString(ids.toMap()).toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }
}
