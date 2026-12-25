package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.util.AppDispatchers
import android.content.Context
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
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
        prepareSessionOnIo(sessionId, cwd)
    }

    private suspend fun prepareSessionOnIo(sessionId: String, cwd: String): Result<Unit, String> {
        val segmentsResult = validateSessionRequest(sessionId, cwd)
        if (segmentsResult is Result.Failure) return segmentsResult
        val segments = (segmentsResult as Result.Success).value
        return gate.withLock { createSessionDirectoriesLocked(sessionId, segments) }
    }

    private fun validateSessionRequest(sessionId: String, cwd: String): Result<List<String>, String> {
        if (!sessionId.matches(SESSION_ID_REGEX)) return Result.Failure("Invalid conversation ID.")
        return parseContainerPath(cwd)
    }

    private fun createSessionDirectoriesLocked(sessionId: String, segments: List<String>): Result<Unit, String> {
        val prepared = ensureDirectoriesLocked()
        if (prepared is Result.Failure) return prepared
        return captureResult(::prepareStorageError) {
            createWorkspaceAndSessionLocked(sessionId, segments)
        }.getOrElse { Result.Failure(it) }
    }

    private fun createWorkspaceAndSessionLocked(sessionId: String, segments: List<String>): Result<Unit, String> {
        val resolved = resolveMountedDirectoryLocked(segments)
        if (resolved is Result.Failure) return resolved
        val directory = (resolved as Result.Success).value
        if (directory != null && !ensureDirectoryExists(directory)) return Result.Failure("Could not create the workspace.")
        if (!ensureDirectoryExists(File(sessions, sessionId))) return Result.Failure("Could not create the session.")
        return Result.Success(Unit)
    }

    private fun parseContainerPath(cwd: String): Result<List<String>, String> {
        if (!hasValidContainerPathChars(cwd)) return Result.Failure("Invalid conversation folder.")
        val segments = nonEmptySegments(cwd)
        if (hasDotSegment(segments)) return Result.Failure("Invalid conversation folder.")
        return Result.Success(segments)
    }

    private fun hasValidContainerPathChars(cwd: String): Boolean {
        if (!cwd.startsWith('/') || '\\' in cwd) return false
        return hasNoControlChars(cwd)
    }

    private fun hasNoControlChars(cwd: String): Boolean {
        for (ch in cwd) {
            if (ch.isISOControl()) return false
        }
        return true
    }

    private fun nonEmptySegments(cwd: String): List<String> {
        val result = mutableListOf<String>()
        for (part in cwd.split('/')) {
            if (part.isNotEmpty()) result.add(part)
        }
        return result
    }

    private fun hasDotSegment(segments: List<String>): Boolean {
        for (segment in segments) {
            if (segment == "." || segment == "..") return true
        }
        return false
    }

    private fun resolveMountedDirectoryLocked(segments: List<String>): Result<File?, String> {
        val mountRoot = mountRootFor(segments.firstOrNull()) ?: return Result.Success(null)
        val relative = segments.drop(1)
        if (relative.isEmpty()) return Result.Success(null)
        if (Files.isSymbolicLink(mountRoot.toPath())) return Result.Failure("Could not create the workspace.")
        return resolveSafeRelativePath(mountRoot.toPath().toRealPath(), relative)
    }

    private fun mountRootFor(head: String?): File? {
        if (head == "projects") return projects
        return if (head == "workspace") workspace else null
    }

    private fun resolveSafeRelativePath(base: Path, relative: List<String>): Result<File?, String> {
        var current = base
        for (segment in relative) {
            current = current.resolve(segment).normalize()
            if (!current.startsWith(base) || Files.isSymbolicLink(current)) {
                return Result.Failure("Could not create the workspace.")
            }
        }
        return Result.Success(current.toFile())
    }

    private fun ensureDirectoriesLocked(): Result<Unit, String> = captureResult(::prepareStorageError) {
        val linux = File(files, "linux")
        if (!ensureDirectoryExists(linux)) return Result.Failure("Could not create agent storage.")
        lockAndCreateDataDirectories(linux)
    }.getOrElse { Result.Failure(it) }

    private fun lockAndCreateDataDirectories(linux: File): Result<Unit, String> =
        RandomAccessFile(File(linux, "installation.lock"), "rw").channel.use { channel ->
            channel.lock().use { createDataDirectories() }
        }

    private fun createDataDirectories(): Result<Unit, String> {
        for (directory in listOf(sessions, projects, workspace, home, temporary)) {
            if (!ensureDirectoryExists(directory)) return Result.Failure("Could not create agent storage.")
        }
        return Result.Success(Unit)
    }

    private fun ensureDirectoryExists(directory: File): Boolean = directory.isDirectory || directory.mkdirs()

    private fun prepareStorageError(error: Exception): String = error.message ?: "Could not prepare agent storage."

    private companion object {
        val SESSION_ID_REGEX = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
