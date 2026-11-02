package com.zoffl.mybot.gateway.projects

import android.util.AtomicFile
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.storage.writeAtomically
import java.io.File
import java.util.UUID

class FolderSessionIds(sessions: File) {
    private val file = AtomicFile(File(sessions, "folders.json"))
    private val loaded = captureResult({ it.message ?: "Could not read folder sessions." }) {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
            file.openRead().use { appJson.decodeFromString<Map<String, String>>(it.readBytes().toString(Charsets.UTF_8)).toMutableMap() }
        } else mutableMapOf()
    }

    fun forDirectory(cwd: String): Result<String, String> {
        val ids = loaded.getOrElse { return Result.Failure(it) }
        ids[cwd]?.let { return Result.Success(it) }
        val id = UUID.randomUUID().toString()
        val next = ids + (cwd to id)
        save(next).getOrElse { return Result.Failure(it) }
        ids[cwd] = id
        return Result.Success(id)
    }

    fun within(cwd: String): Result<List<String>, String> {
        val ids = loaded.getOrElse { return Result.Failure(it) }
        return Result.Success(ids.filterKeys { it == cwd || it.startsWith("$cwd/") }.values.toList())
    }

    fun removeDirectory(cwd: String): Result<Unit, String> {
        val ids = loaded.getOrElse { return Result.Failure(it) }
        val next = ids.filterKeys { it != cwd && !it.startsWith("$cwd/") }
        save(next).getOrElse { return Result.Failure(it) }
        ids.clear()
        ids.putAll(next)
        return Result.Success(Unit)
    }

    private fun save(ids: Map<String, String>): Result<Unit, String> =
        file.writeAtomically({ it.message ?: "Could not save folder sessions." }) { output ->
            output.write(appJson.encodeToString(ids).toByteArray(Charsets.UTF_8))
        }
}
