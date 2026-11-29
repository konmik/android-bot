package com.zoffl.mybot.app.gateway

import android.app.Application
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.captureResult
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlinx.coroutines.withContext

private const val PROJECTS = "projects"

class ProjectStorage(
    private val app: Application,
    private val dispatchers: AppDispatchers,
) {
    suspend fun listProjects(): Result<List<String>, String> = withContext(dispatchers.io) {
        captureResult({ it.message ?: "Could not read projects." }) {
            val projects = Files.createDirectories(hostProjectsDirectory())
            Files.newDirectoryStream(projects).use { directories ->
                directories.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
                    .map { it.fileName.toString() }
            }
        }
    }

    suspend fun createProject(name: String): Result<String, String> = withContext(dispatchers.io) {
        val folder = name.trim()
        if (!isProjectFolderName(folder)) return@withContext Result.Failure("Invalid project folder name.")
        captureResult({ it.message ?: "Could not create the project folder." }) {
            val projects = Files.createDirectories(hostProjectsDirectory())
            try {
                Files.createDirectory(projects.resolve(folder))
            } catch (_: FileAlreadyExistsException) {
                return@withContext Result.Failure("A folder with that name already exists.")
            }
            folder
        }
    }

    suspend fun ensureChatWorkingDirectory(project: String): Result<String, String> = withContext(dispatchers.io) {
        if (!isProjectFolderName(project)) {
            return@withContext Result.Failure("Invalid project folder.")
        }
        captureResult({ it.message ?: "Could not open the project chat." }) {
            val projects = hostProjectsDirectory()
            val directory = projects.resolve(project)
            if (!Files.isDirectory(projects, NOFOLLOW_LINKS) || !Files.isDirectory(directory, NOFOLLOW_LINKS)) {
                return@withContext Result.Failure("The project folder does not exist.")
            }
            val chat = Files.createDirectories(directory.resolve("chat"))
            if (!Files.isDirectory(chat, NOFOLLOW_LINKS)) return@withContext Result.Failure("Invalid project chat folder.")
            chatWorkingDirectory(project)
        }
    }

    fun hostProjectsDirectory(): Path = app.filesDir.toPath().resolve("linux/data/$PROJECTS")
}

fun chatWorkingDirectory(project: String): String = "/$PROJECTS/$project/chat"

private fun isProjectFolderName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name
