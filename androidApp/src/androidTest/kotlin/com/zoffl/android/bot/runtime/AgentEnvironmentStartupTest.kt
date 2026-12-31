package com.zoffl.android.bot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.testDeviceSocketGateway
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.decodeSessionHostEvent
import com.zoffl.android.bot.gateway.runtime.encodeSessionCommand
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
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
        val live = mutableListOf<Pair<HostSessionKey, String>>()
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val retention = try {
            host.retain().assertSuccess()
        } catch (error: Throwable) {
            testDeviceSocketGateway().release(socketRetention)
            throw error
        }
        suspend fun open(session: String): Pair<HostSessionKey, String> {
            val owner = device.register(DisplayPolicy.VirtualOnly)
            var admitted = false
            try {
                val worker = host.openSession(session, "/workspace", owner, DisplayPolicy.VirtualOnly).assertSuccess()
                admitted = true
                return (worker to owner).also(live::add)
            } finally {
                if (!admitted) device.unregister(owner)
            }
        }
        try {
            withTimeout(45_000) {
                val first = open(conversations[0])
                val second = open(conversations[1])
                val secondEvents = host.events(second.first)
                assertFalse(awaitWorkerSnapshot(host, first.first).isBusy)
                val secondSnapshot = secondEvents.first {
                    decodeSessionHostEvent(it.assertSuccess()).assertSuccess() is DecodedWireEvent.Snapshot
                }.assertSuccess()
                assertFalse((decodeSessionHostEvent(secondSnapshot).assertSuccess() as DecodedWireEvent.Snapshot).snapshot.isBusy)

                host.closeSession(first.first)
                val replacement = async { open(conversations[0]) }
                host.awaitClosed(first.first).assertSuccess()
                device.unregister(first.second)
                live.remove(first)
                val request = UUID.randomUUID().toString()
                val abort = encodeSessionCommand(request, "abort")
                host.send(second.first, abort).assertSuccess()
                val reply = secondEvents
                    .first { (decodeSessionHostEvent(it.assertSuccess()).assertSuccess() as? DecodedWireEvent.Response)?.id == request }.assertSuccess()
                assertTrue((decodeSessionHostEvent(reply).assertSuccess() as DecodedWireEvent.Response).success)

                val next = replacement.await()
                assertNotEquals(first.first, next.first)
                assertFalse(awaitWorkerSnapshot(host, next.first).isBusy)
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    withTimeout(30_000) {
                        for ((worker, owner) in live) {
                            host.closeSession(worker)
                            host.awaitClosed(worker).assertSuccess()
                            device.unregister(owner)
                        }
                    }
                } finally {
                    host.release(retention)
                    testDeviceSocketGateway().release(socketRetention)
                    for (id in conversations) File(storage.sessionsDirectory(), id).deleteRecursively()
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
        val projectFolder = "environment-contract-$id"
        val projectCwd = "/projects/$projectFolder"
        val project = File(storage.projectsDirectory(), projectFolder)
        val session = File(storage.sessionsDirectory(), id)
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val retention = try {
            host.retain().assertSuccess()
        } catch (error: Throwable) {
            testDeviceSocketGateway().release(socketRetention)
            throw error
        }
        suspend fun expectOpenFailure(message: String, cwd: String) {
            val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
            try {
                assertEquals(message, host.openSession(id, cwd, owner, DisplayPolicy.VirtualOnly).assertFailure())
            } finally {
                deviceControl.unregister(owner)
            }
        }
        try {
            assertFalse(project.exists())
            assertFalse(session.exists())
            project.writeText("owned project blocker")
            expectOpenFailure("Could not create the workspace.", projectCwd)
            assertEquals("owned project blocker", project.readText())
            assertFalse(session.exists())
            assertTrue(project.delete())
            session.writeText("owned session blocker")
            expectOpenFailure("Could not create the session.", projectCwd)
            assertEquals("owned session blocker", session.readText())
            assertTrue(session.delete())
            val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
            val worker = host.openSession(id, projectCwd, owner, DisplayPolicy.VirtualOnly).assertSuccess()
            try {
                val state = awaitWorkerSnapshot(host, worker)
                assertFalse(state.isBusy)
                assertTrue(state.messages.isEmpty())
                assertTrue(project.isDirectory)
                assertTrue(session.isDirectory)
            } finally {
                host.closeSession(worker)
                withContext(NonCancellable) {
                    withTimeout(30_000) { host.awaitClosed(worker).assertSuccess() }
                    deviceControl.unregister(owner)
                }
            }
        } finally {
            host.release(retention)
            testDeviceSocketGateway().release(socketRetention)
            project.deleteRecursively()
            check(session.parentFile!!.canonicalFile == storage.sessionsDirectory().canonicalFile)
            session.deleteRecursively()
        }
    }
}
