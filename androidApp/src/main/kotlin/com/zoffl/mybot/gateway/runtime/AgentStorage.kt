package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.util.AppDispatchers
import android.content.Context
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AgentStorage(context: Context, private val dispatchers: AppDispatchers) {
    private val files = context.filesDir
    private val root = File(files, "linux/data")
    private val sessions = File(root, "sessions")
    private val projects = File(root, "projects")
    private val workspace = File(root, "workspace")
    private val home = File(root, "home")
    private val temporary = File(root, "tmp")
    private val deviceControl = File(files, "device-control")
    private val deviceControlSocket = File(deviceControl, "control.sock")
    private val gate = Mutex()

    fun dataDirectory(): File = root
    fun sessionsDirectory(): File = sessions
    fun projectsDirectory(): File = projects
    fun workspaceDirectory(): File = workspace
    fun homeDirectory(): File = home
    fun temporaryDirectory(): File = temporary
    fun deviceControlDirectory(): File = deviceControl
    fun deviceControlSocketFile(): File = deviceControlSocket

    suspend fun prepare(): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock { ensureDirectoriesLocked() }
    }

    suspend fun prepareSession(sessionId: String, cwd: String): Result<Unit, String> = withContext(dispatchers.io) {
        if (!sessionId.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))) {
            return@withContext Result.Failure("Invalid conversation ID.")
        }
        val segments = parseContainerPath(cwd).getOrElse { return@withContext Result.Failure(it) }
        gate.withLock {
            val prepared = ensureDirectoriesLocked()
            if (prepared is Result.Failure) return@withLock prepared
            captureResult({ it.message ?: "Could not prepare agent storage." }) {
                val directory = resolveMountedDirectoryLocked(segments).getOrElse { return@withLock Result.Failure(it) }
                if (directory != null && !directory.isDirectory && !directory.mkdirs()) {
                    return@withLock Result.Failure("Could not create the workspace.")
                }
                val session = File(sessions, sessionId)
                if (!session.isDirectory && !session.mkdirs()) return@withLock Result.Failure("Could not create the session.")
            }
        }
    }

    private fun parseContainerPath(cwd: String): Result<List<String>, String> {
        if (!cwd.startsWith('/') || '\\' in cwd || cwd.any { it.isISOControl() }) {
            return Result.Failure("Invalid conversation folder.")
        }
        val segments = cwd.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." }) {
            return Result.Failure("Invalid conversation folder.")
        }
        return Result.Success(segments)
    }

    private fun resolveMountedDirectoryLocked(segments: List<String>): Result<File?, String> {
        val mountRoot = when (segments.firstOrNull()) {
            "projects" -> projects
            "workspace" -> workspace
            else -> return Result.Success(null)
        }
        val relative = segments.drop(1)
        if (relative.isEmpty()) return Result.Success(null)
        if (Files.isSymbolicLink(mountRoot.toPath())) return Result.Failure("Could not create the workspace.")
        val base = mountRoot.toPath().toRealPath()
        var current = base
        for (segment in relative) {
            current = current.resolve(segment).normalize()
            if (!current.startsWith(base) || Files.isSymbolicLink(current)) {
                return Result.Failure("Could not create the workspace.")
            }
        }
        return Result.Success(current.toFile())
    }

    private fun ensureDirectoriesLocked(): Result<Unit, String> = captureResult({ it.message ?: "Could not prepare agent storage." }) {
        val linux = File(files, "linux")
        if (!linux.isDirectory && !linux.mkdirs()) return Result.Failure("Could not create agent storage.")
        RandomAccessFile(File(linux, "installation.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                for (directory in listOf(sessions, projects, workspace, home, temporary)) {
                    if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not create agent storage.")
                }
            }
        }
    }
}
