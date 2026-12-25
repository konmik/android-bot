package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.content.Context
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentStorageIoFailureTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun aProjectWorkspaceIsCreatedUnderProjectsAndCanBeRetried() = runTest {
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root }, mockDispatchers(StandardTestDispatcher(testScheduler)))
        val workspace = File(storage.projectsDirectory(), "notes")
        val sessionId = UUID.randomUUID().toString()
        check(storage.projectsDirectory().mkdirs())
        workspace.writeText("workspace blocker")
        storage.prepareSession(sessionId, "/projects/notes").assertFailure()
        assertFalse(File(storage.sessionsDirectory(), sessionId).exists())

        check(workspace.delete())
        storage.prepareSession(sessionId, "/projects/notes").assertSuccess()
        assertTrue(workspace.isDirectory)
        assertTrue(File(storage.sessionsDirectory(), sessionId).isDirectory)
    }

    @Test
    fun nestedMountedAndUnmountedDirectoriesAreHandledSafely() = runTest {
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root }, mockDispatchers(StandardTestDispatcher(testScheduler)))
        val sessionId = UUID.randomUUID().toString()
        storage.prepareSession(sessionId, "/projects/notes/sub").assertSuccess()
        assertTrue(File(storage.projectsDirectory(), "notes/sub").isDirectory)

        storage.prepareSession(sessionId, "/workspace/scratch").assertSuccess()
        assertTrue(File(storage.workspaceDirectory(), "scratch").isDirectory)

        storage.prepareSession(sessionId, "/other").assertSuccess()
        assertFalse(File(storage.projectsDirectory(), "other").exists())
        assertTrue(File(storage.sessionsDirectory(), sessionId).isDirectory)
    }

    @Test
    fun invalidConversationFoldersAreRejectedBeforeCreatingStorage() = runTest {
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root }, mockDispatchers(StandardTestDispatcher(testScheduler)))
        val sessionId = UUID.randomUUID().toString()
        for (cwd in listOf("notes", "/projects/../escape", "/projects/./notes", "/projects/a\\b", "/projects/bad\u0000name")) {
            storage.prepareSession(sessionId, cwd).assertFailure()
        }
        assertFalse(File(temporary.root, "linux").exists())
    }

    @Test
    fun aBlockedInstallationLockPreservesTheBlockerAndCanBeRetried() = runTest {
        val lock = File(temporary.root, "linux/installation.lock").apply { mkdirs() }
        val marker = File(lock, "keep.txt").apply { writeText("keep this directory") }
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root }, mockDispatchers(StandardTestDispatcher(testScheduler)))
        storage.prepare().assertFailure()
        assertEquals("keep this directory", marker.readText())
        assertTrue(marker.delete())
        assertTrue(lock.delete())
        storage.prepare().assertSuccess()
    }

    @Test
    fun failedNativeIoReleasesTheInstallationLockForTheNextAttempt() = runTest {
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root }, mockDispatchers(StandardTestDispatcher(testScheduler)))
        val blocker = storage.projectsDirectory().apply { parentFile!!.mkdirs(); writeText("blocker") }
        storage.prepare().assertFailure()
        assertTrue(blocker.delete())
        storage.prepare().assertSuccess()
    }

    @Test
    fun cancellationRemainsCancellationAndReleasesTheInstallationLock() = runTest {
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root }, mockDispatchers(StandardTestDispatcher(testScheduler)))
        val cancelled = CancellationException("installation cancelled")
        val thrown = runCatching {
            val job = Job().apply { cancel(cancelled) }
            withContext(job) { storage.prepare() }
        }.exceptionOrNull()
        assertSame(cancelled, thrown)
        storage.prepare().assertSuccess()
    }
}
