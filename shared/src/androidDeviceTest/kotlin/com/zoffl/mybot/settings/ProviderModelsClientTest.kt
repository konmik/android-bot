package com.zoffl.mybot.settings

import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.serialization.appJson
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderModelsClientTest {
    @Test
    fun closingSettingsWhileConnectingClosesTheLateWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderModelsClient({ ProviderContext() }) { _, owner, _ ->
                entered.complete(Unit)
                release.await()
                transport.connection(owner)
            }
            try {
                val result = async(Dispatchers.IO) { runCatching { client.load() } }
                withTimeout(5_000) { entered.await() }
                client.releaseScreen()
                release.complete(Unit)
                assertTrue(withTimeout(5_000) { result.await() }.isFailure)
                withTimeout(5_000) { transport.closed.await() }
                assertNull(client.catalog.value)
                assertNull(client.failure.value)
                assertTrue(transport.commands.isEmpty())
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingTheOpeningRequestDoesNotRetainItsWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderModelsClient({ ProviderContext() }) { _, owner, _ ->
                entered.complete(Unit)
                release.await()
                transport.connection(owner)
            }
            try {
                val request = async(Dispatchers.IO) { client.load() }
                withTimeout(5_000) { entered.await() }
                request.cancel()
                release.complete(Unit)
                withTimeout(5_000) { request.cancelAndJoin(); transport.closed.await() }
                assertNull(client.catalog.value)
                assertTrue(transport.commands.isEmpty())
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingAQueuedLoginDoesNotStartItOrCancelTheNextAttempt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderModelsClient({ ProviderContext() }) { _, owner, _ ->
                entered.complete(Unit)
                release.await()
                transport.connection(owner)
            }
            try {
                val load = async(Dispatchers.IO) { client.load() }
                withTimeout(5_000) { entered.await() }
                val cancelled = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.login("native", "oauth") } }
                client.cancelAuth()
                release.complete(Unit)
                val first = transport.command()
                assertEquals("get_catalog", first.getValue("type").jsonPrimitive.content)
                transport.respond(first, ProviderCatalog())
                withTimeout(5_000) { load.await() }
                assertTrue(withTimeout(5_000) { cancelled.await() }.isFailure)
                assertTrue(transport.commands.isEmpty())
                val next = async(Dispatchers.IO) { client.login("native", "oauth") }
                val command = transport.command()
                assertEquals("login", command.getValue("type").jsonPrimitive.content)
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { next.await() }
                assertFalse(client.auth.value.running)
            } finally { client.close() }
        }
    }

    @Test
    fun aStoppedWorkerEndsRefreshAndKeepsTheReceivedCatalog() = runBlocking {
        for (fatal in listOf(false, true)) Transport().use { transport ->
            val client = ProviderModelsClient({ ProviderContext() }) { _, owner, _ -> transport.connection(owner) }
            try {
                val expected = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")), refreshing = true)
                val request = async(Dispatchers.IO) { client.load() }
                transport.respond(transport.command(), expected)
                assertEquals(expected, withTimeout(5_000) { request.await() })
                if (fatal) transport.event(buildJsonObject { put("type", "fatal"); put("error", "Native worker disconnected.") })
                else transport.end()
                val failure = withTimeout(5_000) { client.failure.first { it != null } }
                assertEquals(if (fatal) "Native worker disconnected." else "Provider settings stopped.", failure)
                assertEquals(expected.models, client.catalog.value?.models)
                assertFalse(requireNotNull(client.catalog.value).refreshing)
            } finally { client.close() }
        }
    }

    @Test
    fun connectionAndCommandUseTheSameCapturedProject(): Unit = runBlocking {
        val original = ProviderContext("project-session", "/projects/actual", ModelRef("native", "model"))
        var context = original
        val entered = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderModelsClient({ context }) { _, owner, cwd ->
                entered.complete(cwd)
                release.await()
                transport.connection(owner)
            }
            try {
                val request = async(Dispatchers.IO) { client.load() }
                assertEquals(original.cwd, withTimeout(5_000) { entered.await() })
                context = ProviderContext()
                release.complete(Unit)
                val command = transport.command()
                assertEquals(appJson.encodeToJsonElement(original), command.getValue("context"))
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { request.await() }
            } finally { client.close() }
        }
    }

    @Test
    fun providerRequestsWaitForTheRealServiceBindingAndKeepItsProject() = runBlocking {
        val binding = ProviderContextBinding()
        val actual = ProviderContext("session", "/projects/real-project")
        Transport().use { transport ->
            val opened = CompletableDeferred<String>()
            val client = ProviderModelsClient(binding::current) { _, owner, cwd ->
                opened.complete(cwd)
                transport.connection(owner)
            }
            try {
                val request = async(start = CoroutineStart.UNDISPATCHED) { client.load() }
                assertFalse(opened.isCompleted)
                binding.bind { actual }
                val command = transport.command()
                assertEquals(actual.cwd, withTimeout(5_000) { opened.await() })
                assertEquals(appJson.encodeToJsonElement(actual), command.getValue("context"))
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { request.await() }
                val query = async(Dispatchers.IO) { client.query(ProviderQuery()) }
                val next = transport.command()
                assertEquals(appJson.encodeToJsonElement(actual), next.getValue("context"))
                transport.respond(next, ProviderCatalog())
                withTimeout(5_000) { query.await() }
                binding.disconnect()
                assertTrue(runCatching { binding.current() }.isFailure)
                val rebound = actual.copy(sessionId = "other", cwd = "/projects/other")
                binding.bind { rebound }
                assertEquals(rebound, binding.current())
            } finally { client.close() }
        }
    }

    private class Transport : AutoCloseable {
        private val input = PipedInputStream(16_384)
        private val events = PipedOutputStream(input)
        val closed = CompletableDeferred<Unit>()
        val commands = LinkedBlockingQueue<JsonObject>()
        private val output = object : OutputStream() {
            private val pending = ByteArrayOutputStream()
            override fun write(value: Int) {
                if (value == 10) {
                    commands.add(appJson.parseToJsonElement(pending.toString("UTF-8")).jsonObject)
                    pending.reset()
                } else pending.write(value)
            }
        }

        fun connection(owner: String) = AgentConnection(input, output, null) {
            end()
            DeviceControl.unregister(owner)
            closed.complete(Unit)
        }

        suspend fun command(): JsonObject = withContext(Dispatchers.IO) {
            checkNotNull(commands.poll(5, TimeUnit.SECONDS)) { "No command received." }
        }

        fun respond(command: JsonObject, catalog: ProviderCatalog) = event(buildJsonObject {
            put("type", "response")
            put("id", command.getValue("id").jsonPrimitive.content)
            put("success", true)
            put("data", appJson.encodeToJsonElement(catalog))
        })

        fun event(value: JsonObject) {
            events.write((value.toString() + "\n").toByteArray())
            events.flush()
        }

        fun end() = events.close()
        override fun close() { end(); input.close() }
    }
}
