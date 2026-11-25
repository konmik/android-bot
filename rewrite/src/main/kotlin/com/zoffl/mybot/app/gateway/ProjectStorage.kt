package com.zoffl.mybot.app.gateway

import android.app.Application
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.captureResult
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
            val projects = Files.createDirectories(projectsDirectory())
            Files.newDirectoryStream(projects).use { directories ->
                directories.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
                    .map { it.fileName.toString() }
                    .sortedWith(String.CASE_INSENSITIVE_ORDER.then(naturalOrder()))
            }
        }
    }

    fun projectsDirectory(): Path = app.filesDir.toPath().resolve("linux/data/$PROJECTS")
}
