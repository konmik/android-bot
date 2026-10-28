package com.zoffl.mybot.runtime

import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.serialization.appJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeLifecycleTest {
    @Test
    fun openingAConversationPassesItsFolderAndDeviceOwnerToTheSharedAgent() {
        FakeAgentProcess().use { process ->
            val connection = AgentRuntime(process).open("conversation", "/projects/my project", "phone-owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)

            assertEquals(appJson.parseToJsonElement("""{"type":"open","sessionId":"conversation","cwd":"/projects/my project","deviceOwner":"phone-owner","displayPolicy":"PhysicalAllowed","settings":false}"""), process.command())

            connection.close()
        }
    }

    @Test
    fun fragmentedPromptWritesArriveAsOneCompleteCommand() {
        FakeAgentProcess().use { process ->
            val connection = AgentRuntime(process).open("conversation", "/workspace", "phone-owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            process.command()

            connection.output.write("{\"type\":\"prompt\",\"message\":\"First".toByteArray())
            assertTrue("A partial prompt must not be sent", process.commands.isEmpty())
            connection.output.write(" second\"}\n{\"type\":\"abort\"}\n".toByteArray())

            assertEquals(appJson.parseToJsonElement("""{"type":"command","sessionId":"conversation","command":{"type":"prompt","message":"First second"}}"""), process.command())
            assertEquals(appJson.parseToJsonElement("""{"type":"command","sessionId":"conversation","command":{"type":"abort"}}"""), process.command())
            connection.close()
        }
    }

    @Test
    fun interleavedAgentRepliesReachOnlyTheirOwnConversationInOrder() = runBlocking {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            val chat = runtime.open("chat", "/workspace", "chat-owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            val project = runtime.open("project", "/projects/demo", "project-owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            process.command()
            process.command()

            process.event("project", """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"role":"assistant","content":"Project answer"}]}}""")
            process.event("chat", """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"role":"assistant","content":"First chat answer"}]}}""")
            process.event("chat", """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"role":"assistant","content":"Second chat answer"}]}}""")
            process.event("chat", """{"type":"closed"}""")
            process.event("project", """{"type":"closed"}""")

            assertEquals(listOf("First chat answer", "Second chat answer"), events(chat).map { ChatState().receive(decodeSessionEvent(it.toString())).messages.single().text })
            assertEquals(listOf("Project answer"), events(project).map { ChatState().receive(decodeSessionEvent(it.toString())).messages.single().text })
            assertFalse(runtime.isAccepting())
            chat.close()
            project.close()
        }
    }

    @Test
    fun closingWaitsForAcknowledgementAndLeavesOtherSessionsRunning() = runBlocking {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            val id = UUID.randomUUID().toString()
            val first = runtime.open(id, "/one", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            val other = runtime.open(UUID.randomUUID().toString(), "/two", "other", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            process.command()
            process.command()
            assertThrows(IllegalStateException::class.java) { runtime.open(id, "/again", "again", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed) }
            assertThrows(IllegalStateException::class.java) { runBlocking { AgentRuntime.awaitAvailable(id) } }
            first.close()
            first.close()
            assertEquals("close", process.command()["type"]?.jsonPrimitive?.content)
            assertTrue(process.commands.isEmpty())
            assertTrue(runtime.isAccepting())
            assertTrue(AgentRuntime.hasClosingSessions())
            assertEquals(emptyList<JsonObject>(), events(first))
            val available = async(start = CoroutineStart.UNDISPATCHED) { AgentRuntime.awaitAvailable(id) }
            assertFalse(available.isCompleted)
            process.event(id, "{\"type\":\"late\"}")
            process.event(id, "{\"type\":\"closed\"}")
            withTimeout(5_000) { available.await() }
            val reopened = runtime.open(id, "/reopened", "new-owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            assertEquals("/reopened", process.command()["cwd"]?.jsonPrimitive?.content)
            other.close()
            reopened.close()
            assertFalse(runtime.isAccepting())
        }
    }

    @Test
    fun reservationsRejectTheSameSessionAcrossProcessesAndReleaseAfterEof() = runBlocking {
        FakeAgentProcess().use { firstProcess ->
            FakeAgentProcess().use { secondProcess ->
                val first = AgentRuntime(firstProcess)
                val second = AgentRuntime(secondProcess)
                val id = UUID.randomUUID().toString()
                val connection = first.open(id, "/one", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
                assertThrows(IllegalStateException::class.java) { second.open(id, "/two", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed) }
                firstProcess.finish()
                assertEquals("fatal", events(connection).single()["type"]?.jsonPrimitive?.content)
                withTimeout(5_000) { AgentRuntime.awaitAvailable(id) }
                val replacement = second.open(id, "/two", "replacement", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
                replacement.close()
            }
        }
    }

    @Test
    fun eofAndMalformedOutputDeliverFatalAfterAlreadyQueuedEvents() = runBlocking {
        for (malformed in listOf(false, true)) {
            FakeAgentProcess().use { process ->
                val runtime = AgentRuntime(process)
                val id = UUID.randomUUID().toString()
                val connection = runtime.open(id, "/project", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
                process.event("unregistered", "{\"type\":\"ignored\"}")
                process.event(id, "{\"type\":\"ready\"}")
                if (malformed) process.raw("not-json\n") else process.finish()
                val received = events(connection)
                assertEquals(listOf("ready", "fatal"), received.map { it["type"]?.jsonPrimitive?.content })
                assertEquals("The shared agent process stopped.", received.last()["error"]?.jsonPrimitive?.content)
                assertFalse(runtime.isAccepting())
                assertThrows(IllegalStateException::class.java) { runtime.open(UUID.randomUUID().toString(), "/late", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed) }
                connection.close()
            }
        }
    }

    @Test
    fun failedOpenReleasesTheReservationAndStopsAccepting() = runBlocking {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            val id = UUID.randomUUID().toString()
            process.failWrites = true
            assertThrows(IOException::class.java) { runtime.open(id, "/one", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed) }
            assertFalse(runtime.isAccepting())
            withTimeout(5_000) { AgentRuntime.awaitAvailable(id) }
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            FakeAgentProcess().use { replacement ->
                val connection = AgentRuntime(replacement).open(id, "/two", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
                connection.close()
            }
        }
    }

    @Test
    fun closedConversationsCannotSendFurtherCommands() {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            val connection = runtime.open(UUID.randomUUID().toString(), "/one", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            connection.output.write("{\"type\":\"unfinished\"".toByteArray())
            connection.close()
            assertThrows(IllegalStateException::class.java) { connection.output.write(10) }
            assertFalse(runtime.isAccepting())
        }
    }

    @Test
    fun unusedRuntimesCanBeStoppedRepeatedly() {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            runtime.closeIfUnused()
            runtime.closeIfUnused()
            assertFalse(runtime.isAccepting())
        }
    }

    @Test
    fun runtimeOwnersKeepTheSameHostAfterTheLastConversationCloses() = runBlocking {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            val firstOwner = runtime.retain()
            val secondOwner = runtime.retain()
            val id = UUID.randomUUID().toString()
            val connection = runtime.open(id, "/workspace", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            process.command()
            connection.close()
            assertEquals("close", process.command()["type"]?.jsonPrimitive?.content)
            assertTrue(runtime.isAccepting())
            process.event(id, "{\"type\":\"closed\"}")
            withTimeout(5_000) { AgentRuntime.awaitAvailable(id) }
            firstOwner.close()
            firstOwner.close()
            runtime.closeIfUnused()
            assertTrue(runtime.isAccepting())
            val replacement = runtime.open(id, "/workspace", "replacement-owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            assertEquals("open", process.command()["type"]?.jsonPrimitive?.content)
            secondOwner.close()
            assertTrue(runtime.isAccepting())
            replacement.close()
            assertFalse(runtime.isAccepting())
        }
    }

    @Test
    fun cancellingTheLastRuntimeOwnerStopsAnUnusedHost() = runBlocking {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            val acquired = CompletableDeferred<Unit>()
            val owner = launch {
                runtime.retain().use {
                    acquired.complete(Unit)
                    awaitCancellation()
                }
            }
            acquired.await()
            assertTrue(runtime.isAccepting())
            owner.cancelAndJoin()
            assertFalse(runtime.isAccepting())
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun malformedCommandsAreRejectedBeforeTheyReachTheAgent() = runBlocking {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            val id = UUID.randomUUID().toString()
            val connection = runtime.open(id, "/one", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            process.command()
            runtime.closeIfUnused()
            assertTrue(runtime.isAccepting())
            connection.output.write("{\"type\":".toByteArray())
            assertThrows(IllegalArgumentException::class.java) { connection.output.write(10) }
            assertTrue(process.commands.isEmpty())
            connection.close()
        }
    }

    @Test
    fun brokenCommandPipesTerminateTheAgentAndAllowTheConversationToReopen() = runBlocking {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            val id = UUID.randomUUID().toString()
            val connection = runtime.open(id, "/two", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            process.command()
            process.failWrites = true
            assertThrows(IOException::class.java) { connection.output.write("{\"type\":\"abort\"}\n".toByteArray()) }
            assertFalse(runtime.isAccepting())
            assertEquals("fatal", events(connection).single()["type"]?.jsonPrimitive?.content)
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            withTimeout(5_000) { AgentRuntime.awaitAvailable(id) }
            FakeAgentProcess().use { replacement ->
                AgentRuntime(replacement).open(id, "/replacement", "replacement-owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed).close()
            }
            connection.close()
        }
    }

    @Test
    fun eventStreamsSupportSingleByteReadsAndZeroLengthBuffers() = runBlocking {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            val id = UUID.randomUUID().toString()
            val connection = runtime.open(id, "/project", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            assertEquals(0, connection.input.read(ByteArray(0), 0, 0))
            process.event(id, "{\"type\":\"ready\"}")
            process.event(id, "{\"type\":\"closed\"}")
            val text = withTimeout(5_000) {
                runInterruptible(Dispatchers.IO) {
                    val bytes = ByteArrayOutputStream()
                    var value = connection.input.read()
                    while (value != -1) {
                        bytes.write(value)
                        value = connection.input.read()
                    }
                    bytes.toString("UTF-8")
                }
            }
            assertEquals("{\"type\":\"ready\"}\n", text)
            assertEquals(-1, connection.input.read(ByteArray(4), 1, 2))
            connection.input.close()
            connection.close()
        }
    }

    @Test
    fun closeStillFinishesTheInputWhenTheProcessPipeHasFailed() = runBlocking {
        FakeAgentProcess().use { process ->
            val runtime = AgentRuntime(process)
            val id = UUID.randomUUID().toString()
            val connection = runtime.open(id, "/project", "owner", com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
            process.failWrites = true
            connection.close()
            assertEquals(emptyList<JsonObject>(), events(connection))
            assertFalse(runtime.isAccepting())
            withTimeout(5_000) { AgentRuntime.awaitAvailable(id) }
        }
    }

    @Test
    fun connectionShutdownRunsOnlyOnceEvenWhenItThrows() {
        val input = ByteArrayInputStream(byteArrayOf(1))
        val output = ByteArrayOutputStream()
        val errors = ByteArrayInputStream(byteArrayOf(2))
        val calls = AtomicInteger()
        val connection = AgentConnection(input, output, errors) {
            calls.incrementAndGet()
            throw IOException("shutdown")
        }
        assertThrows(IOException::class.java) { connection.close() }
        connection.close()
        assertEquals(1, calls.get())
    }

    private suspend fun events(connection: AgentConnection): List<JsonObject> = withTimeout(5_000) {
        runInterruptible(Dispatchers.IO) {
            connection.input.bufferedReader().readLines().map { appJson.parseToJsonElement(it).jsonObject }
        }
    }

    private class FakeAgentProcess : Process(), AutoCloseable {
        private val eventInput = PipedInputStream(16_384)
        private val eventOutput = PipedOutputStream(eventInput)
        private val stopped = CountDownLatch(1)
        val commands = LinkedBlockingQueue<JsonObject>()
        @Volatile var failWrites = false
        private val commandOutput = object : OutputStream() {
            private val pending = ByteArrayOutputStream()

            @Synchronized
            override fun write(value: Int) {
                if (failWrites) {
                    throw IOException("pipe closed")
                }
                if (value == 10) {
                    commands.add(appJson.parseToJsonElement(pending.toString("UTF-8")).jsonObject)
                    pending.reset()
                } else pending.write(value)
            }

            override fun close() = finish()
        }

        fun command(): JsonObject = checkNotNull(commands.poll(5, TimeUnit.SECONDS)) { "No command received" }

        fun event(id: String, event: String) = raw("{\"sessionId\":\"$id\",\"event\":$event}\n")

        fun raw(line: String) {
            eventOutput.write(line.toByteArray(Charsets.UTF_8))
            eventOutput.flush()
        }

        fun finish() {
            stopped.countDown()
            eventOutput.close()
        }

        override fun getInputStream() = eventInput
        override fun getOutputStream() = commandOutput
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun isAlive() = stopped.count > 0
        override fun waitFor(): Int {
            stopped.await()
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit) = stopped.await(timeout, unit)
        override fun exitValue(): Int {
            check(!isAlive)
            return 0
        }
        override fun destroy() {
            finish()
        }
        override fun destroyForcibly(): Process {
            finish()
            return this
        }
        override fun close() = finish()
    }
}
