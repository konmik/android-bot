package com.zoffl.mybot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.io.File
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class AgentEnvironmentStartupTest {
    @Test
    fun blockedConversationDirectoriesPreserveTheirFilesAndCanBeRetried() = runBlocking {
        val dependencies = GlobalContext.get()
        val storage = dependencies.get<AgentStorage>()
        val host = dependencies.get<AgentHostGateway>()
        val deviceControl = dependencies.get<AndroidDeviceControl>()
        val id = UUID.randomUUID().toString()
        val project = File(storage.projects, "environment-contract-$id")
        val session = File(storage.sessions, id)
        val retention = host.retain().assertSuccess()
        try {
            assertFalse(project.exists())
            assertFalse(session.exists())
            project.writeText("owned project blocker")
            var owner = deviceControl.register(DisplayPolicy.VirtualOnly)
            assertEquals("Could not create the workspace.", host.open(id, "/workspace", owner, directory = project).assertFailure())
            assertEquals("owned project blocker", project.readText())
            assertFalse(session.exists())
            session.writeText("owned session blocker")
            owner = deviceControl.register(DisplayPolicy.VirtualOnly)
            assertEquals("Could not create the session.", host.open(id, "/workspace", owner).assertFailure())
            assertEquals("owned session blocker", session.readText())
            assertTrue(session.delete())
            owner = deviceControl.register(DisplayPolicy.VirtualOnly)
            val worker = host.open(id, "/workspace", owner).assertSuccess()
            try {
                val state = readWorkerState(host, worker)
                assertFalse(state.isBusy)
                assertTrue(state.messages.isEmpty())
                assertTrue(session.isDirectory)
            } finally {
                host.close(worker)
                withContext(NonCancellable) { withTimeout(30_000) { host.awaitClosed(worker).assertSuccess() } }
            }
        } finally {
            host.release(retention)
            project.delete()
            check(session.parentFile!!.canonicalFile == storage.sessions.canonicalFile)
            session.deleteRecursively()
        }
    }
}
