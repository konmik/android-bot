package com.zoffl.mybot.gateway.projects

import android.util.AtomicFile
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.writeAtomically
import java.io.File
import java.util.UUID

class FolderSessionIds(sessions: File) {
    private val file = AtomicFile(File(sessions, "folders.json"))
    private val loaded = captureResult({ it.message ?: "Could not read folder sessions." }) {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
            file.openRead().use { appJson.decodeFromString<Map<String, String>>(it.readBytes().toString(Charsets.UTF_8)).toMutableMap() }
        } else mutableMapOf()
    }
    private val scheduledFile = AtomicFile(File(sessions, "scheduled-sessions.json"))
    private val scheduled = captureResult({ it.message ?: "Could not read scheduled sessions." }) {
        if (scheduledFile.baseFile.exists() || File(scheduledFile.baseFile.path + ".bak").exists()) {
            scheduledFile.openRead().use { appJson.decodeFromString<Map<String, String>>(it.readBytes().toString(Charsets.UTF_8)) }
        } else emptyMap()
    }.map { it.toMutableMap() }

    fun createScheduled(cwd: String): Result<String, String> {
        val ids = scheduled.getOrElse { return Result.Failure(it) }
        val id = UUID.randomUUID().toString()
        saveScheduled(ids + (id to cwd)).getOrElse { return Result.Failure(it) }
        ids[id] = cwd
        return Result.Success(id)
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
        val runs = scheduled.getOrElse { return Result.Failure(it) }
        return Result.Success(ids.filterKeys { it == cwd || it.startsWith("$cwd/") }.values.toList() +
            runs.filterValues { it == cwd || it.startsWith("$cwd/") }.keys)
    }

    fun removeDirectory(cwd: String): Result<Unit, String> {
        val ids = loaded.getOrElse { return Result.Failure(it) }
        val runs = scheduled.getOrElse { return Result.Failure(it) }
        val next = ids.filterKeys { it != cwd && !it.startsWith("$cwd/") }
        val remaining = runs.filterValues { it != cwd && !it.startsWith("$cwd/") }
        saveScheduled(remaining).getOrElse { return Result.Failure(it) }
        runs.clear()
        runs.putAll(remaining)
        save(next).getOrElse { return Result.Failure(it) }
        ids.clear()
        ids.putAll(next)
        return Result.Success(Unit)
    }

    private fun save(ids: Map<String, String>): Result<Unit, String> =
        file.writeAtomically({ it.message ?: "Could not save folder sessions." }) { output ->
            output.write(appJson.encodeToString(ids).toByteArray(Charsets.UTF_8))
        }

    private fun saveScheduled(ids: Map<String, String>): Result<Unit, String> =
        scheduledFile.writeAtomically({ it.message ?: "Could not save scheduled sessions." }) { output ->
            output.write(appJson.encodeToString(ids).toByteArray(Charsets.UTF_8))
        }
}
