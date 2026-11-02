package com.zoffl.mybot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.util.appJson
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext
import com.zoffl.mybot.gateway.runtime.AgentEnvironment
import com.zoffl.mybot.gateway.runtime.AgentRuntimePool
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent

@LargeTest
class AgentEnvironmentStartupTest {
    @Test
    fun blockedConversationDirectoriesPreserveTheirFilesAndCanBeRetried() = runBlocking {
        val dependencies = GlobalContext.get()
        val storage = dependencies.get<AgentStorage>()
        val runtimes = dependencies.get<AgentRuntimePool>()
        val environment = dependencies.get<AgentEnvironment>()
        val reservations = dependencies.get<AgentRuntimeReservations>()
        val deviceControl = dependencies.get<AndroidDeviceControl>()
        val id = UUID.randomUUID().toString()
        val project = File(storage.projects, "environment-contract-$id")
        val session = File(storage.sessions, id)
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
        try {
            runtimes.retain().assertSuccess().use {
                try {
                    assertFalse(project.exists())
                    assertFalse(session.exists())
                    project.writeText("owned project blocker")
                    assertEquals("Could not create the workspace.", environment.open(project, id, owner).assertFailure())
                    assertEquals("owned project blocker", project.readText())
                    assertFalse(session.exists())
                    session.writeText("owned session blocker")
                    assertEquals("Could not create the session.", environment.open(null, id, owner).assertFailure())
                    assertEquals("owned session blocker", session.readText())
                    assertTrue(session.delete())
                    environment.open(null, id, owner).assertSuccess().use { connection ->
                        val state = withTimeout(30_000) {
                            runInterruptible(Dispatchers.IO) {
                                val reader = connection.input.bufferedReader()
                                fun events() = generateSequence { reader.readLine()?.let { decodeSessionEvent(it).assertSuccess() } }
                                assertEquals("ready", events().first { it.type == "ready" || it.type == "fatal" }.type)
                                val requestId = UUID.randomUUID().toString()
                                connection.output.write((appJson.encodeToString(SessionCommand(requestId, "get_state")) + "\n").toByteArray())
                                connection.output.flush()
                                val response = events().first { it.type == "fatal" || it.type == "response" && it.id == requestId }
                                assertEquals("response", response.type)
                                assertTrue(response.success)
                                checkNotNull(response.data)
                            }
                        }
                        assertFalse(state.isBusy)
                        assertTrue(state.messages.isEmpty())
                        assertTrue(session.isDirectory)
                    }
                } finally {
                    withContext(NonCancellable) { withTimeout(30_000) { reservations.awaitAvailable(id).assertSuccess() } }
                }
            }
        } finally {
            deviceControl.unregister(owner)
            project.delete()
            check(session.parentFile!!.canonicalFile == storage.sessions.canonicalFile)
            session.deleteRecursively()
        }
    }
}
