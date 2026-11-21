package com.zoffl.mybot.runtime

import android.app.Application
import android.content.Context
import com.zoffl.mybot.SlowTest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.LinuxProcessId
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@Category(SlowTest::class)
class AgentHostGatewayBehaviorTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun conversationsRouteIndependentlyAndRetentionsKeepTheHostAlive() = runBlocking {
        withTimeout(10_000) {
            val host = Host()
            val retained = host.gateway.retain().assertSuccess()
            val firstId = UUID.randomUUID().toString()
            val secondId = UUID.randomUUID().toString()
            val first = host.gateway.open(firstId, "/workspace", "first-owner").assertSuccess()
            val second = host.gateway.open(secondId, "/projects/two", "second-owner", settings = true).assertSuccess()
            val firstOpen = host.commands.receive()
            val secondOpen = host.commands.receive()
            assertEquals(firstId, firstOpen.getValue("sessionId").jsonPrimitive.content)
            assertEquals("second-owner", secondOpen.getValue("deviceOwner").jsonPrimitive.content)
            assertEquals("/projects/two", secondOpen.getValue("cwd").jsonPrimitive.content)
            assertEquals("true", secondOpen.getValue("settings").jsonPrimitive.content)
            host.gateway.send(first, buildJsonObject { put("type", "get_state") }).assertSuccess()
            val command = host.commands.receive()
            assertEquals(firstId, command.getValue("sessionId").jsonPrimitive.content)
            assertEquals("get_state", command.getValue("command").jsonObject.getValue("type").jsonPrimitive.content)
            repeat(200) { host.event(firstId, buildJsonObject { put("type", "snapshot"); put("text", "x".repeat(500)) }) }
            val ready = buildJsonObject { put("type", "ready") }
            host.event(secondId, ready)
            assertEquals(ready, host.gateway.events(second).first())
            host.gateway.close(first)
            host.gateway.close(first)
            assertEquals(firstId, host.commands.receive().getValue("sessionId").jsonPrimitive.content)
            host.gateway.send(first, buildJsonObject { put("type", "prompt") }).assertFailure()
            host.event(firstId, buildJsonObject { put("type", "closed") })
            host.gateway.awaitClosed(first).assertSuccess()
            assertTrue(host.alive.get())
            host.gateway.close(second)
            assertEquals(secondId, host.commands.receive().getValue("sessionId").jsonPrimitive.content)
            host.event(secondId, buildJsonObject { put("type", "closed") })
            host.gateway.awaitClosed(second).assertSuccess()
            assertTrue(host.alive.get())
            host.gateway.release(retained)
            host.gateway.release(retained)
            host.stopped.await()
            assertFalse(host.alive.get())
            coVerify(exactly = 1) { host.launcher.openHost() }
            verify(exactly = 1) { host.device.unregister("first-owner") }
            verify(exactly = 1) { host.device.unregister("second-owner") }
        }
    }

    @Test
    fun closingKeepsStorageOwnedUntilWorkerExitAndDeviceCleanup() = runBlocking {
        withTimeout(10_000) {
            val cleanup = Job()
            val host = Host(cleanup = cleanup)
            val id = UUID.randomUUID().toString()
            val worker = host.gateway.open(id, "/workspace", "owner").assertSuccess()
            host.commands.receive()
            host.gateway.open(id, "/workspace", "duplicate").assertFailure()
            host.gateway.protectStorage(setOf(id)).assertFailure()
            host.gateway.close(worker)
            host.commands.receive()
            val removal = async { host.gateway.protectStorage(setOf(id)) }
            host.event(id, buildJsonObject { put("type", "closed") })
            host.cleaning.await()
            assertFalse(removal.isCompleted)
            cleanup.complete()
            val claim = removal.await().assertSuccess()
            host.gateway.awaitClosed(worker).assertSuccess()
            host.gateway.open(id, "/workspace", "replacement").assertFailure()
            host.gateway.protectStorage(setOf(id)).assertFailure()
            host.gateway.releaseStorage(claim)
            val next = host.gateway.protectStorage(setOf(id)).assertSuccess()
            host.gateway.releaseStorage(next)
            host.stopped.await()
        }
    }

    @Test
    fun malformedOutputFailsTheSessionAndReleasesItAfterProcessStop() = runBlocking {
        withTimeout(10_000) {
            val host = Host()
            val id = UUID.randomUUID().toString()
            val worker = host.gateway.open(id, "/workspace", "owner").assertSuccess()
            host.commands.receive()
            host.stdout.send("{invalid json")
            assertEquals("fatal", host.gateway.events(worker).first().getValue("type").jsonPrimitive.content)
            host.gateway.awaitClosed(worker).assertSuccess()
            host.stopped.await()
            assertFalse(host.alive.get())
            val claim = host.gateway.protectStorage(setOf(id)).assertSuccess()
            host.gateway.releaseStorage(claim)
        }
    }

    @Test
    fun aWriteFailureEndsEveryWorkerWithoutReleasingLiveProcessOwnership() = runBlocking {
        withTimeout(10_000) {
            val host = Host()
            val firstId = UUID.randomUUID().toString()
            val secondId = UUID.randomUUID().toString()
            val first = host.gateway.open(firstId, "/workspace", "first-owner").assertSuccess()
            val second = host.gateway.open(secondId, "/workspace", "second-owner").assertSuccess()
            host.commands.receive()
            host.commands.receive()
            host.failWrites.set(true)
            host.gateway.send(first, buildJsonObject { put("type", "get_state") }).assertSuccess()
            val failure = host.gateway.events(second).first()
            assertTrue(failure.getValue("error").jsonPrimitive.content.contains("host input failed"))
            host.gateway.awaitClosed(first).assertSuccess()
            host.gateway.awaitClosed(second).assertSuccess()
            host.stopped.await()
            assertFalse(host.alive.get())
        }
    }

    private inner class Host(cleanup: Job = Job().apply { complete() }) {
        val alive = AtomicBoolean(true)
        val failWrites = AtomicBoolean()
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val cleaning = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val stdout = Channel<String>(Channel.UNLIMITED)
        private val id = LinuxProcessId(UUID.randomUUID())
        val launcher = mockk<LinuxProcesses> {
            coEvery { openHost() } returns Result.Success(id)
            coEvery { send(id, any(), false) } coAnswers {
                if (failWrites.get()) Result.Failure("host input failed")
                else {
                    commands.send(appJson.parseToJsonElement(secondArg<String>()).jsonObject)
                    Result.Success(Unit)
                }
            }
            coEvery { nextLine(id) } coAnswers { Result.Success(stdout.receiveCatching().getOrNull()) }
            coEvery { nextDiagnostic(id) } returns Result.Success(null)
            coEvery { awaitExit(id) } coAnswers { stopped.await(); Result.Success(0) }
            coEvery { release(id) } answers {
                alive.set(false)
                stdout.close()
                stopped.complete(Unit)
                Result.Success(Unit)
            }
        }
        val device = mockk<AndroidDeviceControl> {
            every { displayPolicy(any()) } returns Result.Success(DisplayPolicy.VirtualOnly)
            every { unregister(any()) } answers { cleaning.complete(Unit); cleanup }
        }
        private val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.newFolder() })
        val gateway = AgentHostGateway(launcher, storage, device, Dispatchers.IO)

        fun event(id: String, event: JsonObject) {
            stdout.trySend(buildJsonObject { put("sessionId", id); put("event", event) }.toString())
        }
    }
}
