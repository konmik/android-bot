package com.zoffl.mybot.runtime

import io.mockk.every

import io.mockk.mockk

import android.content.Context

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.zoffl.mybot.gateway.runtime.AgentStorage

class AgentStorageIoFailureTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun aRelativeWorkspaceIsCreatedUnderProjectsAndCanBeRetried() {
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root })
        val workspace = File(storage.projects, "notes")
        val sessionId = UUID.randomUUID().toString()
        check(storage.projects.mkdirs())
        workspace.writeText("workspace blocker")
        storage.prepareSession(sessionId, File("notes")).assertFailure()
        assertFalse(File(storage.sessions, sessionId).exists())

        check(workspace.delete())
        storage.prepareSession(sessionId, File("notes")).assertSuccess()
        assertTrue(workspace.isDirectory)
        assertTrue(File(storage.sessions, sessionId).isDirectory)
    }

    @Test
    fun aBlockedInstallationLockPreservesTheBlockerAndCanBeRetried() {
        val lock = File(temporary.root, "linux/installation.lock").apply { mkdirs() }
        val marker = File(lock, "keep.txt").apply { writeText("keep this directory") }
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root })
        var called = false
        storage.prepare { called = true; Result.Success(Unit) }.assertFailure()
        assertFalse(called)
        assertEquals("keep this directory", marker.readText())
        assertTrue(marker.delete())
        assertTrue(lock.delete())
        assertEquals("recovered", storage.prepare { Result.Success("recovered") }.assertSuccess())
    }

    @Test
    fun failedNativeIoReleasesTheInstallationLockForTheNextAttempt() {
        val file = File(temporary.root, "configuration.txt")
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root })
        val error = storage.prepare { Result.Success(file.readText()) }.assertFailure()
        assertTrue(error.contains("configuration.txt"))
        file.writeText("restored configuration")
        assertEquals("restored configuration", storage.prepare { Result.Success(file.readText()) }.assertSuccess())
    }

    @Test
    fun cancellationRemainsCancellationAndReleasesTheInstallationLock() {
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.root })
        val cancelled = CancellationException("installation cancelled")
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            storage.prepare<Unit> { throw cancelled }.assertSuccess()
        })
        assertEquals("next installation", storage.prepare { Result.Success("next installation") }.assertSuccess())
    }
}
