package com.zoffl.mybot.app.stateful

import android.app.Application
import com.zoffl.mybot.app.gateway.PROJECTS_RELATIVE_PATH
import com.zoffl.mybot.app.gateway.PiRuntimeInstaller
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.Stateful
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.stateful
import com.zoffl.mybot.app.util.watchSubfolders
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

sealed interface ProjectsState {
    data object Loading : ProjectsState
    data class Ready(val projects: List<String>) : ProjectsState
    data object Unavailable : ProjectsState
}

private val projectNameOrder = String.CASE_INSENSITIVE_ORDER.then(naturalOrder())
private val INVALID_FOLDER_NAMES = setOf("", ".", "..")

class ProjectStore(
    app: Application,
    private val installer: PiRuntimeInstaller,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(dispatchers.io)
    private val projectsFolder = app.filesDir.toPath().resolve(PROJECTS_RELATIVE_PATH)
    private val stateful: Stateful<ProjectsState> = stateful(
        scope = scope,
        initial = ProjectsState.Loading,
        reduce = { snapshot -> toProjectsState(snapshot) },
        combined = watchProjectsAfterInstall(),
    )
    val state: StateFlow<ProjectsState> = stateful.state

    private fun watchProjectsAfterInstall(): Flow<Result<List<String>, String>> = flow {
        when (val installed = installer.ensureInstalledRoot()) {
            is Result.Success -> emitAll(watchSubfolders(projectsFolder))
            is Result.Failure -> emit(installed)
        }
    }

    suspend fun createProject(name: String): Result<String, String> = withContext(dispatchers.io) {
        val folder = name.trim()
        if (!isValidFolderName(folder)) return@withContext Result.Failure("Invalid project folder name.")
        captureResult({ it.message ?: "Could not create the project folder." }) {
            try {
                Files.createDirectory(projectsFolder.resolve(folder))
            } catch (_: FileAlreadyExistsException) {
                return@withContext Result.Failure("A folder with that name already exists.")
            }
            folder
        }
    }
}

private fun toProjectsState(snapshot: Result<List<String>, String>): ProjectsState = when (snapshot) {
    is Result.Success -> ProjectsState.Ready(snapshot.value.sortedWith(projectNameOrder))
    is Result.Failure -> ProjectsState.Unavailable
}

private fun isValidFolderName(name: String): Boolean =
    name !in INVALID_FOLDER_NAMES && '/' !in name && '\\' !in name
