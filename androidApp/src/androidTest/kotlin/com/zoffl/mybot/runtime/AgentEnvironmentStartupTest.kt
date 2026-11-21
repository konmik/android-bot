package com.zoffl.mybot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.io.File
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class AgentEnvironmentStartupTest {
    @Test
    fun closingOneWorkerKeepsAnotherReachableAndAllowsReopening() = runBlocking {
        val dependencies = GlobalContext.get()
        val storage = dependencies.get<AgentStorage>()
        val host = dependencies.get<AgentHostGateway>()
        val device = dependencies.get<AndroidDeviceControl>()
        val conversations = List(2) { UUID.randomUUID().toString() }
        val live = mutableListOf<AgentWorkerId>()
        val retention = host.retain().assertSuccess()
        suspend fun open(session: String): AgentWorkerId {
            val owner = device.register(DisplayPolicy.VirtualOnly)
            var admitted = false
            try {
                val worker = host.open(session, "/workspace", owner).assertSuccess()
                admitted = true
                live.add(worker)
                return worker
            } finally {
                if (!admitted) device.unregister(owner).join()
            }
        }
        try {
            withTimeout(45_000) {
                val first = open(conversations[0])
                val second = open(conversations[1])
                assertFalse(awaitWorkerSnapshot(host, first).isBusy)
                assertFalse(awaitWorkerSnapshot(host, second).isBusy)

                host.close(first)
                val replacement = async { open(conversations[0]) }
                host.awaitClosed(first).assertSuccess()
                live.remove(first)
                val request = UUID.randomUUID().toString()
                host.sendConversation(second, SessionCommand(request, "abort")).assertSuccess()
                val reply = host.conversationEvents(second).first { it.assertSuccess().id == request }.assertSuccess()
                assertTrue(reply.success)

                val next = replacement.await()
                assertNotEquals(first, next)
                assertFalse(awaitWorkerSnapshot(host, next).isBusy)
                host.awaitClosed(first).assertSuccess()
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    withTimeout(30_000) {
                        for (worker in live) {
                            host.close(worker)
                            host.awaitClosed(worker).assertSuccess()
                        }
                    }
                } finally {
                    host.release(retention)
                    for (id in conversations) File(storage.sessions, id).deleteRecursively()
                }
            }
        }
    }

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
        suspend fun expectOpenFailure(message: String, directory: File? = null) {
            val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
            try {
                assertEquals(message, host.open(id, "/workspace", owner, directory = directory).assertFailure())
            } finally {
                deviceControl.unregister(owner).join()
            }
        }
        try {
            assertFalse(project.exists())
            assertFalse(session.exists())
            project.writeText("owned project blocker")
            expectOpenFailure("Could not create the workspace.", project)
            assertEquals("owned project blocker", project.readText())
            assertFalse(session.exists())
            session.writeText("owned session blocker")
            expectOpenFailure("Could not create the session.")
            assertEquals("owned session blocker", session.readText())
            assertTrue(session.delete())
            val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
            val worker = host.open(id, "/workspace", owner).assertSuccess()
            try {
                val state = awaitWorkerSnapshot(host, worker)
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
