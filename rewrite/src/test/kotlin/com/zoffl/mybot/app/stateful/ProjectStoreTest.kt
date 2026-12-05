package com.zoffl.mybot.app.stateful

import android.app.Application
import com.zoffl.mybot.app.gateway.PROJECTS_RELATIVE_PATH
import com.zoffl.mybot.app.gateway.PiRuntimeInstaller
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectStoreTest {
    @Test
    fun startsInLoadingAndSortsProjectsCaseInsensitivelyAfterInstall() = withStore { root, installed, store ->
        assertEquals(ProjectsState.Loading, store.state.value)

        val projectsFolder = Files.createDirectories(root.resolve(PROJECTS_RELATIVE_PATH))
        Files.createDirectory(projectsFolder.resolve("zeta"))
        Files.createDirectory(projectsFolder.resolve("Beta"))
        Files.createDirectory(projectsFolder.resolve("alpha"))
        installed.value = Result.Success(root.toFile())

        assertEquals(
            ProjectsState.Ready(listOf("alpha", "Beta", "zeta")),
            awaitState(store) { it is ProjectsState.Ready },
        )
    }

    @Test
    fun updatesReadyListWhenFoldersChangeOnDisk() = withStore { root, installed, store ->
        val projectsFolder = Files.createDirectories(root.resolve(PROJECTS_RELATIVE_PATH))
        val alpha = Files.createDirectory(projectsFolder.resolve("alpha"))
        installed.value = Result.Success(root.toFile())
        awaitState(store) { it == ProjectsState.Ready(listOf("alpha")) }

        val beta = Files.createDirectory(projectsFolder.resolve("Beta"))
        awaitState(store) { it == ProjectsState.Ready(listOf("alpha", "Beta")) }

        val renamed = Files.move(alpha, projectsFolder.resolve("renamed"))
        awaitState(store) { it == ProjectsState.Ready(listOf("Beta", "renamed")) }

        Files.delete(beta)
        Files.delete(renamed)
        awaitState(store) { it == ProjectsState.Ready(emptyList()) }
    }

    @Test
    fun transitionsToUnavailableWhenInstallationFails() = withStore { _, installed, store ->
        installed.value = Result.Failure("Install failed.")

        assertEquals(ProjectsState.Unavailable, awaitState(store) { it == ProjectsState.Unavailable })
    }

    @Test
    fun transitionsToUnavailableWhenProjectsFolderIsMissing() = withStore { root, installed, store ->
        installed.value = Result.Success(root.toFile())

        assertEquals(ProjectsState.Unavailable, awaitState(store) { it == ProjectsState.Unavailable })
    }

    @Test
    fun createProjectValidatesCreatesFolderAndRejectsDuplicates() = withStore { root, installed, store ->
        val projectsFolder = Files.createDirectories(root.resolve(PROJECTS_RELATIVE_PATH))
        Files.createDirectory(projectsFolder.resolve("zeta"))
        installed.value = Result.Success(root.toFile())
        awaitState(store) { it == ProjectsState.Ready(listOf("zeta")) }

        assertEquals(Result.Success("Alpha"), store.createProject(" Alpha "))
        assertTrue(Files.isDirectory(projectsFolder.resolve("Alpha")))
        awaitState(store) { it == ProjectsState.Ready(listOf("Alpha", "zeta")) }

        assertEquals(Result.Failure("A folder with that name already exists."), store.createProject("Alpha"))
        assertEquals(Result.Failure("Invalid project folder name."), store.createProject("../bad"))
        assertEquals(Result.Failure("Invalid project folder name."), store.createProject("   "))
        assertEquals(Result.Failure("Invalid project folder name."), store.createProject("."))
        assertEquals(Result.Failure("Invalid project folder name."), store.createProject(".."))
        assertEquals(Result.Failure("Invalid project folder name."), store.createProject("a\\b"))
    }

    private suspend fun awaitState(
        store: ProjectStore,
        predicate: (ProjectsState) -> Boolean,
    ): ProjectsState = withTimeout(5.seconds) {
        store.state.first(predicate)
    }

    private fun withStore(
        block: suspend (Path, MutableStateFlow<Result<File, String>?>, ProjectStore) -> Unit,
    ) = runBlocking {
        val root = Files.createTempDirectory("project-store-test")
        val executor = Executors.newCachedThreadPool()
        val installed = MutableStateFlow<Result<File, String>?>(null)
        try {
            val dispatcher = executor.asCoroutineDispatcher()
            val app = mockk<Application> {
                every { filesDir } returns root.toFile()
            }
            val installer = mockk<PiRuntimeInstaller> {
                coEvery { ensureInstalledRoot() } coAnswers { installed.filterNotNull().first() }
            }
            val dispatchers = mockk<AppDispatchers> {
                every { io } returns dispatcher
            }
            val store = ProjectStore(app, installer, dispatchers)
            block(root, installed, store)
        } finally {
            installed.value = Result.Failure("Cancelled.")
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            root.toFile().deleteRecursively()
        }
    }
}
