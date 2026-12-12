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
    val deviceControl = File(files, "device-control")
    val deviceControlSocket = File(deviceControl, "control.sock")

    fun prepareSession(sessionId: String, directory: File?): Result<Unit, String> {
        if (!sessionId.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))) {
            return Result.Failure("Invalid conversation ID.")
        }
        return prepare {
            val workingDirectory = directory?.let { projects.resolve(it) }
            if (workingDirectory != null && !workingDirectory.isDirectory && !workingDirectory.mkdirs()) {
                return@prepare Result.Failure("Could not create the workspace.")
            }
            val session = File(sessions, sessionId)
            if (!session.isDirectory && !session.mkdirs()) Result.Failure("Could not create the session.")
            else Result.Success(Unit)
        }
    }

    fun <T> prepare(action: () -> Result<T, String>): Result<T, String> = synchronized(storageLock) {
        captureResult({ it.message ?: "Could not prepare agent storage." }) {
            val linux = File(files, "linux")
            if (!linux.isDirectory && !linux.mkdirs()) return@synchronized Result.Failure("Could not create agent storage.")
            RandomAccessFile(File(linux, "installation.lock"), "rw").channel.use { channel ->
                channel.lock().use {
                    for (directory in listOf(sessions, projects, workspace, home, temporary)) {
                        if (!directory.isDirectory && !directory.mkdirs()) return@synchronized Result.Failure("Could not create agent storage.")
                    }
                    action()
                }
            }
        }.getOrElse { return@synchronized Result.Failure(it) }
    }

    private val storageLock = Any()
}
