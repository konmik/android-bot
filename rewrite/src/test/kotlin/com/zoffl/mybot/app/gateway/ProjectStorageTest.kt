package com.zoffl.mybot.app.gateway

import android.app.Application
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectStorageTest {
    @Test
    fun emitsInitialProjectFoldersAndIgnoresRegularFiles() = withStorage(
        prepare = { projectsDir ->
            Files.createDirectories(projectsDir)
            Files.createDirectory(projectsDir.resolve("alpha"))
            Files.createDirectory(projectsDir.resolve("beta"))
            Files.writeString(projectsDir.resolve("notes.txt"), "not a project")
        },
    ) { storage ->
        val snapshot = withTimeout(5.seconds) { storage.receiveProjects() }

        assertEquals(setOf("alpha", "beta"), snapshot.folderSet())
    }

    @Test
    fun emitsUpdatedProjectsOnExternalCreateRenameAndDelete() = withStorage { storage ->
        val projectsDir = storage.hostProjectsDirectory()
        assertEquals(Result.Success(emptyList<String>()), withTimeout(5.seconds) { storage.receiveProjects() })

        val alpha = Files.createDirectory(projectsDir.resolve("alpha"))
        awaitProjects(storage, setOf("alpha"))

        val beta = Files.move(alpha, projectsDir.resolve("beta"))
        awaitProjects(storage, setOf("beta"))

        Files.delete(beta)
        awaitProjects(storage, emptySet())
    }

    @Test
    fun emitsCreatedProjectAutomaticallyOnCreateProject() = withStorage { storage ->
        assertEquals(Result.Success(emptyList<String>()), withTimeout(5.seconds) { storage.receiveProjects() })

        assertEquals(Result.Success("gamma"), storage.createProject("gamma"))

        awaitProjects(storage, setOf("gamma"))
    }

    @Test
    fun emitsFailureWhenProjectsPathIsBlockedByRegularFile() = withStorage(
        prepare = { projectsDir ->
            Files.createDirectories(projectsDir.parent)
            Files.writeString(projectsDir, "blocking file")
        },
    ) { storage ->
        val snapshot = withTimeout(5.seconds) { storage.receiveProjects() }

        assertEquals(Result.Failure("Could not read projects."), snapshot)
    }

    @Test
    fun shuttingDownWatcherReleasesWatchServiceAndClosesUpdates() = runBlocking {
        val root = Files.createTempDirectory("project-storage-shutdown-test")
        val executor = Executors.newCachedThreadPool()
        try {
            val app = mockk<Application> {
                every { filesDir } returns root.toFile()
            }
            val dispatcher = executor.asCoroutineDispatcher()
            val dispatchers = mockk<AppDispatchers> {
                every { io } returns dispatcher
            }
            val storage = ProjectStorage(app, dispatchers)

            assertEquals(Result.Success(emptyList<String>()), withTimeout(5.seconds) { storage.receiveProjects() })

            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))

            assertEquals(Result.Failure("Could not read projects."), withTimeout(5.seconds) { storage.receiveProjects() })
            assertTrue(root.toFile().deleteRecursively())
            assertFalse(Files.exists(root))
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun awaitProjects(storage: ProjectStorage, expected: Set<String>) = withTimeout(5.seconds) {
        while (true) {
            when (val snapshot = storage.receiveProjects()) {
                is Result.Success -> if (snapshot.value.toSet() == expected) return@withTimeout
                is Result.Failure -> throw AssertionError("Unexpected failure: ${snapshot.error}")
            }
        }
    }

    private fun withStorage(
        prepare: (Path) -> Unit = {},
        block: suspend CoroutineScope.(ProjectStorage) -> Unit,
    ) = runBlocking {
        val root: Path = Files.createTempDirectory("project-storage-test")
        val executor = Executors.newCachedThreadPool()
        try {
            prepare(root.resolve("linux/data/projects"))
            val app = mockk<Application> {
                every { filesDir } returns root.toFile()
            }
            val dispatcher = executor.asCoroutineDispatcher()
            val dispatchers = mockk<AppDispatchers> {
                every { io } returns dispatcher
            }
            block(ProjectStorage(app, dispatchers))
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            root.toFile().deleteRecursively()
        }
    }
}

private fun Result<List<String>, String>?.folderSet(): Set<String>? =
    (this as? Result.Success)?.value?.toSet()
