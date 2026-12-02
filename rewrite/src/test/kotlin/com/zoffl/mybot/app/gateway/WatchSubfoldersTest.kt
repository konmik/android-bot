package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.util.Result
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchSubfoldersTest {
    @Test
    fun emitsInitialSubfoldersAndIgnoresRegularFiles() = withWatcher(
        prepare = { root ->
            val items = Files.createDirectory(root.resolve("items"))
            Files.createDirectory(items.resolve("alpha"))
            Files.createDirectory(items.resolve("beta"))
            Files.writeString(items.resolve("notes.txt"), "not a folder")
        },
    ) { root, dispatcher ->
        val snapshot = withTimeout(5.seconds) {
            withContext(dispatcher) { watchSubfolders(root.resolve("items")).first() }
        }

        assertEquals(setOf("alpha", "beta"), snapshot.subfolderSet())
    }

    @Test
    fun emitsUpdatedSubfoldersOnExternalCreateRenameAndDelete() = withWatcher { root, dispatcher ->
        val folder = Files.createDirectories(root.resolve("workspace/items"))
        val updates = Channel<Result<List<String>, String>>(Channel.UNLIMITED)
        val watcher = launch(dispatcher) { watchSubfolders(folder).collect { updates.send(it) } }
        try {
            assertEquals(Result.Success(emptyList<String>()), withTimeout(5.seconds) { updates.receive() })

            val alpha = Files.createDirectory(folder.resolve("alpha"))
            awaitSubfolders(updates, setOf("alpha"))

            val beta = Files.move(alpha, folder.resolve("beta"))
            awaitSubfolders(updates, setOf("beta"))

            Files.delete(beta)
            awaitSubfolders(updates, emptySet())
        } finally {
            watcher.cancelAndJoin()
        }
    }

    @Test
    fun watchesIndependentFoldersSeparately() = withWatcher { root, dispatcher ->
        val firstFolder = Files.createDirectory(root.resolve("first"))
        val secondFolder = Files.createDirectory(root.resolve("second"))
        val firstUpdates = Channel<Result<List<String>, String>>(Channel.UNLIMITED)
        val secondUpdates = Channel<Result<List<String>, String>>(Channel.UNLIMITED)
        val firstWatcher = launch(dispatcher) { watchSubfolders(firstFolder).collect { firstUpdates.send(it) } }
        val secondWatcher = launch(dispatcher) { watchSubfolders(secondFolder).collect { secondUpdates.send(it) } }
        try {
            assertEquals(Result.Success(emptyList<String>()), withTimeout(5.seconds) { firstUpdates.receive() })
            assertEquals(Result.Success(emptyList<String>()), withTimeout(5.seconds) { secondUpdates.receive() })

            Files.createDirectory(firstFolder.resolve("one"))
            Files.createDirectory(secondFolder.resolve("two"))

            awaitSubfolders(firstUpdates, setOf("one"))
            awaitSubfolders(secondUpdates, setOf("two"))
        } finally {
            firstWatcher.cancelAndJoin()
            secondWatcher.cancelAndJoin()
        }
    }

    @Test
    fun emitsFailureWhenWatchedFolderDoesNotExist() = withWatcher { root, dispatcher ->
        val snapshot = withTimeout(5.seconds) {
            withContext(dispatcher) { watchSubfolders(root.resolve("missing")).first() }
        }

        assertTrue(snapshot is Result.Failure)
        assertFalse(Files.exists(root.resolve("missing")))
    }

    @Test
    fun emitsFailureWhenWatchedPathIsRegularFile() = withWatcher(
        prepare = { root ->
            Files.writeString(root.resolve("blocked"), "blocking file")
        },
    ) { root, dispatcher ->
        val snapshot = withTimeout(5.seconds) {
            withContext(dispatcher) { watchSubfolders(root.resolve("blocked")).first() }
        }

        assertTrue(snapshot is Result.Failure)
    }

    @Test
    fun cancellingWatcherReleasesWatchServiceAndAllowsFolderDeletion() = runBlocking {
        val root = Files.createTempDirectory("watch-subfolders-cancel-test")
        val folder = Files.createDirectory(root.resolve("items"))
        val executor = Executors.newCachedThreadPool()
        try {
            val dispatcher = executor.asCoroutineDispatcher()
            val updates = Channel<Result<List<String>, String>>(Channel.UNLIMITED)
            val watcher = launch(dispatcher) {
                watchSubfolders(folder).collect { updates.send(it) }
            }

            assertEquals(Result.Success(emptyList<String>()), withTimeout(5.seconds) { updates.receive() })

            watcher.cancelAndJoin()

            assertTrue(root.toFile().deleteRecursively())
            assertFalse(Files.exists(root))
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun shuttingDownWatcherExecutorReleasesWatchServiceAndEmitsFailure() = runBlocking {
        val root = Files.createTempDirectory("watch-subfolders-shutdown-test")
        val folder = Files.createDirectory(root.resolve("items"))
        val executor = Executors.newCachedThreadPool()
        try {
            val dispatcher = executor.asCoroutineDispatcher()
            val updates = Channel<Result<List<String>, String>>(Channel.UNLIMITED)
            val watcher = launch(dispatcher) {
                watchSubfolders(folder).collect { updates.send(it) }
            }

            assertEquals(Result.Success(emptyList<String>()), withTimeout(5.seconds) { updates.receive() })

            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))

            val failure = withTimeout(5.seconds) { updates.receive() }
            watcher.join()
            assertTrue(failure is Result.Failure)
            assertTrue(root.toFile().deleteRecursively())
            assertFalse(Files.exists(root))
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun awaitSubfolders(
        updates: Channel<Result<List<String>, String>>,
        expected: Set<String>,
    ) = withTimeout(5.seconds) {
        while (true) {
            when (val snapshot = updates.receive()) {
                is Result.Success -> if (snapshot.value.toSet() == expected) return@withTimeout
                is Result.Failure -> throw AssertionError("Unexpected failure: ${snapshot.error}")
            }
        }
    }

    private fun withWatcher(
        prepare: (Path) -> Unit = {},
        block: suspend CoroutineScope.(Path, CoroutineDispatcher) -> Unit,
    ) = runBlocking {
        val root: Path = Files.createTempDirectory("watch-subfolders-test")
        val executor = Executors.newCachedThreadPool()
        try {
            prepare(root)
            block(root, executor.asCoroutineDispatcher())
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            root.toFile().deleteRecursively()
        }
    }
}

private fun Result<List<String>, String>?.subfolderSet(): Set<String>? =
    (this as? Result.Success)?.value?.toSet()
