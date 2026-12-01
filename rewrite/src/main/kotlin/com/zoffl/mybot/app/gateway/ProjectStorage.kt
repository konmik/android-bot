package com.zoffl.mybot.app.gateway

import android.app.Application
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.captureResult
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.WatchKey
import java.nio.file.WatchService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

private const val PROJECTS = "projects"
private const val READ_PROJECTS_ERROR = "Could not read projects."

class ProjectStorage(
    private val app: Application,
    private val dispatchers: AppDispatchers,
) {
    private val updates = Channel<Result<List<String>, String>>(Channel.CONFLATED)

    init {
        CoroutineScope(dispatchers.io).launch { watchProjects() }
    }

    suspend fun receiveProjects(): Result<List<String>, String> =
        updates.receiveCatching().getOrNull() ?: Result.Failure(READ_PROJECTS_ERROR)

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

    private suspend fun watchProjects() {
        try {
            val result = captureResult(READ_PROJECTS_ERROR) {
                FileSystems.getDefault().newWatchService().use { watchDirectory(it) }
            }
            if (result is Result.Failure) updates.trySend(result)
        } finally {
            updates.close()
        }
    }

    private suspend fun watchDirectory(service: WatchService) {
        val projects = hostProjectsDirectory()
        var key = ensureAndWatch(projects, service)
        while (true) {
            val folders = try {
                readProjectFolders(projects)
            } catch (_: NoSuchFileException) {
                key.cancel()
                key = ensureAndWatch(projects, service)
                readProjectFolders(projects)
            }
            updates.trySend(Result.Success(folders))
            val signaled = runInterruptible { service.take() }
            signaled.pollEvents()
            if (signaled !== key) {
                signaled.cancel()
            } else if (!signaled.reset()) {
                key.cancel()
                key = ensureAndWatch(projects, service)
            }
        }
    }
}

fun chatWorkingDirectory(project: String): String = "/$PROJECTS/$project/chat"

private fun ensureAndWatch(projects: Path, watch: WatchService): WatchKey =
    Files.createDirectories(projects).register(watch, ENTRY_CREATE, ENTRY_DELETE)

private fun readProjectFolders(projects: Path): List<String> =
    Files.newDirectoryStream(projects).use { directories ->
        directories.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
            .map { it.fileName.toString() }
    }

private fun isProjectFolderName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name
