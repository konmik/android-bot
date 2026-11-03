package com.zoffl.mybot.gateway.runtime

import android.content.Context

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.io.File
import java.io.RandomAccessFile

class AgentStorage(context: Context) {
    private val files = context.filesDir

    val root = File(files, "linux/data")
    val sessions = File(root, "sessions")
    val projects = File(root, "projects")
    val workspace = File(root, "workspace")
    val home = File(root, "home")
    val temporary = File(root, "tmp")

    fun <T> prepare(action: () -> Result<T, String>): Result<T, String> = synchronized(storageLock) {
        captureResult({ it.message ?: "Could not prepare agent storage." }) {
            val linux = File(files, "linux")
            if (!linux.isDirectory && !linux.mkdirs()) return@synchronized Result.Failure("Could not create agent storage.")
            RandomAccessFile(File(linux, "installation.lock"), "rw").channel.use { channel ->
                channel.lock().use {
                    migrate().getOrElse { return@synchronized Result.Failure(it) }
                    action()
                }
            }
        }.getOrElse { return@synchronized Result.Failure(it) }
    }

    private fun migrate(): Result<Unit, String> {
        return captureResult({ it.message ?: "Could not prepare agent storage." }) {
        val legacy = File(files, "linux/rootfs")
        if (!root.isDirectory && !root.mkdirs()) return Result.Failure("Could not create agent storage.")
        val marker = File(root, ".migrated")
        if (!marker.exists()) {
            for ((name, target) in listOf("sessions" to sessions, "projects" to projects, "workspace" to workspace)) {
                val source = File(legacy, name)
                if (source.exists()) {
                    if (target.exists()) return Result.Failure("Both previous and current $name data exist. Agent storage needs repair.")
                    if (!source.renameTo(target)) return Result.Failure("Could not migrate $name data.")
                }
            }
            marker.writeText("1")
        }
        for (directory in listOf(sessions, projects, workspace, home, temporary)) {
            if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not create agent storage.")
        }
    }
    }

    private val storageLock = Any()
}
