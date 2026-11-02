package com.zoffl.mybot.runtime

import io.mockk.mockk
import io.mockk.every
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.util.appJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.IgnorableReturnValue
import java.io.Closeable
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
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import org.koin.core.context.GlobalContext
import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.gateway.runtime.AgentRuntime
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.gateway.runtime.receive

class RuntimeLifecycleTest {
    private val reservations = AgentRuntimeReservations()
    private val deviceControl = GlobalContext.get().get<AndroidDeviceControl>()
    @Test
    fun openingAConversationPassesItsFolderAndDeviceOwnerToTheSharedAgent() {
        ProcessScenario().use { process ->
            val connection = AgentRuntime(process.mock, reservations, deviceControl).open("conversation", "/projects/my project", "phone-owner", DisplayPolicy.PhysicalAllowed).assertSuccess()

            assertEquals(appJson.parseToJsonElement("""{"type":"open","sessionId":"conversation","cwd":"/projects/my project","deviceOwner":"phone-owner","displayPolicy":"PhysicalAllowed","settings":false}"""), process.command())

            connection.close()
        }
    }

    @Test
    fun fragmentedPromptWritesArriveAsOneCompleteCommand() {
        ProcessScenario().use { process ->
            val connection = AgentRuntime(process.mock, reservations, deviceControl).open("conversation", "/workspace", "phone-owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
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
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            val chat = runtime.open("chat", "/workspace", "chat-owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
            val project = runtime.open("project", "/projects/demo", "project-owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
            process.command()
            process.command()

            process.event("project", """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"role":"assistant","content":"Project answer"}]}}""")
            process.event("chat", """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"role":"assistant","content":"First chat answer"}]}}""")
            process.event("chat", """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"role":"assistant","content":"Second chat answer"}]}}""")
            process.event("chat", """{"type":"closed"}""")
            process.event("project", """{"type":"closed"}""")

            assertEquals(listOf("First chat answer", "Second chat answer"), events(chat).map { ChatState().receive(decodeSessionEvent(it.toString()).assertSuccess()).messages.single().text })
            assertEquals(listOf("Project answer"), events(project).map { ChatState().receive(decodeSessionEvent(it.toString()).assertSuccess()).messages.single().text })
            assertFalse(runtime.isAccepting())
            chat.close()
            project.close()
        }
    }

    @Test
    fun closingWaitsForAcknowledgementAndLeavesOtherSessionsRunning() = runBlocking {
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            val id = UUID.randomUUID().toString()
            val first = runtime.open(id, "/one", "owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
            val other = runtime.open(UUID.randomUUID().toString(), "/two", "other", DisplayPolicy.PhysicalAllowed).assertSuccess()
            process.command()
            process.command()
            runtime.open(id, "/again", "again", DisplayPolicy.PhysicalAllowed).assertFailure()
            runBlocking { reservations.awaitAvailable(id) }.assertFailure()
            first.close()
            first.close()
            assertEquals("close", process.command()["type"]?.jsonPrimitive?.content)
            assertTrue(process.commands.isEmpty())
            assertTrue(runtime.isAccepting())
            assertTrue(reservations.hasClosingSessions())
            assertEquals(emptyList<JsonObject>(), events(first))
            val available = async(start = CoroutineStart.UNDISPATCHED) { reservations.awaitAvailable(id).assertSuccess() }
            assertFalse(available.isCompleted)
            process.event(id, "{\"type\":\"late\"}")
            process.event(id, "{\"type\":\"closed\"}")
            withTimeout(5_000) { available.await() }
            val reopened = runtime.open(id, "/reopened", "new-owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
            assertEquals("/reopened", process.command()["cwd"]?.jsonPrimitive?.content)
            other.close()
            reopened.close()
            assertFalse(runtime.isAccepting())
        }
    }

    @Test
    fun reservationsRejectTheSameSessionAcrossProcessesAndReleaseAfterEof() = runBlocking {
        ProcessScenario().use { firstProcess ->
            ProcessScenario().use { secondProcess ->
                val first = AgentRuntime(firstProcess.mock, reservations, deviceControl)
                val second = AgentRuntime(secondProcess.mock, reservations, deviceControl)
                val id = UUID.randomUUID().toString()
                val connection = first.open(id, "/one", "owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
                second.open(id, "/two", "owner", DisplayPolicy.PhysicalAllowed).assertFailure()
                firstProcess.finish()
                assertEquals("fatal", events(connection).single()["type"]?.jsonPrimitive?.content)
                withTimeout(5_000) { reservations.awaitAvailable(id).assertSuccess() }
                val replacement = second.open(id, "/two", "replacement", DisplayPolicy.PhysicalAllowed).assertSuccess()
                replacement.close()
            }
        }
    }

    @Test
    fun eofAndMalformedOutputDeliverFatalAfterAlreadyQueuedEvents() = runBlocking {
        for (malformed in listOf(false, true)) {
            ProcessScenario().use { process ->
                val runtime = AgentRuntime(process.mock, reservations, deviceControl)
                val id = UUID.randomUUID().toString()
                val connection = runtime.open(id, "/project", "owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
                process.event("unregistered", "{\"type\":\"ignored\"}")
                process.event(id, "{\"type\":\"ready\"}")
                if (malformed) process.raw("not-json\n") else process.finish()
                val received = events(connection)
                assertEquals(listOf("ready", "fatal"), received.map { it["type"]?.jsonPrimitive?.content })
                assertEquals("The shared agent process stopped.", received.last()["error"]?.jsonPrimitive?.content)
                assertFalse(runtime.isAccepting())
                runtime.open(UUID.randomUUID().toString(), "/late", "owner", DisplayPolicy.PhysicalAllowed).assertFailure()
                connection.close()
            }
        }
    }

    @Test
    fun failedOpenReleasesTheReservationAndStopsAccepting() = runBlocking {
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            val id = UUID.randomUUID().toString()
            process.failWrites = true
            runtime.open(id, "/one", "owner", DisplayPolicy.PhysicalAllowed).assertFailure()
            assertFalse(runtime.isAccepting())
            withTimeout(5_000) { reservations.awaitAvailable(id).assertSuccess() }
            assertTrue(process.mock.waitFor(5, TimeUnit.SECONDS))
            ProcessScenario().use { replacement ->
                val connection = AgentRuntime(replacement.mock, reservations, deviceControl).open(id, "/two", "owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
                connection.close()
            }
        }
    }

    @Test
    fun closedConversationsCannotSendFurtherCommands() {
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            val connection = runtime.open(UUID.randomUUID().toString(), "/one", "owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
            connection.output.write("{\"type\":\"unfinished\"".toByteArray())
            connection.close()
            assertThrows(IOException::class.java) { connection.output.write(10) }
            assertFalse(runtime.isAccepting())
        }
    }

    @Test
    fun unusedRuntimesCanBeStoppedRepeatedly() {
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            runtime.closeIfUnused()
            runtime.closeIfUnused()
            assertFalse(runtime.isAccepting())
        }
    }

    @Test
    fun runtimeOwnersKeepTheSameHostAfterTheLastConversationCloses() = runBlocking {
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            val firstOwner = runtime.retain().assertSuccess()
            val secondOwner = runtime.retain().assertSuccess()
            val id = UUID.randomUUID().toString()
            val connection = runtime.open(id, "/workspace", "owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
            process.command()
            connection.close()
            assertEquals("close", process.command()["type"]?.jsonPrimitive?.content)
            assertTrue(runtime.isAccepting())
            process.event(id, "{\"type\":\"closed\"}")
            withTimeout(5_000) { reservations.awaitAvailable(id).assertSuccess() }
            firstOwner.close()
            firstOwner.close()
            runtime.closeIfUnused()
            assertTrue(runtime.isAccepting())
            val replacement = runtime.open(id, "/workspace", "replacement-owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
            assertEquals("open", process.command()["type"]?.jsonPrimitive?.content)
            secondOwner.close()
            assertTrue(runtime.isAccepting())
            replacement.close()
            assertFalse(runtime.isAccepting())
        }
    }

    @Test
    fun cancellingTheLastRuntimeOwnerStopsAnUnusedHost() = runBlocking {
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            val acquired = CompletableDeferred<Unit>()
            val owner = launch {
                runtime.retain().assertSuccess().use {
                    acquired.complete(Unit)
                    awaitCancellation()
                }
            }
            acquired.await()
            assertTrue(runtime.isAccepting())
            owner.cancelAndJoin()
            assertFalse(runtime.isAccepting())
            assertTrue(process.mock.waitFor(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun malformedCommandsAreRejectedBeforeTheyReachTheAgent() = runBlocking {
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            val id = UUID.randomUUID().toString()
            val connection = runtime.open(id, "/one", "owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
            process.command()
            runtime.closeIfUnused()
            assertTrue(runtime.isAccepting())
            connection.output.write("{\"type\":".toByteArray())
            assertThrows(IOException::class.java) { connection.output.write(10) }
            assertTrue(process.commands.isEmpty())
            connection.close()
        }
    }

    @Test
    fun brokenCommandPipesTerminateTheAgentAndAllowTheConversationToReopen() = runBlocking {
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            val id = UUID.randomUUID().toString()
            val connection = runtime.open(id, "/two", "owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
            process.command()
            process.failWrites = true
            assertThrows(IOException::class.java) { connection.output.write("{\"type\":\"abort\"}\n".toByteArray()) }
            assertFalse(runtime.isAccepting())
            assertEquals("fatal", events(connection).single()["type"]?.jsonPrimitive?.content)
            assertTrue(process.mock.waitFor(5, TimeUnit.SECONDS))
            withTimeout(5_000) { reservations.awaitAvailable(id).assertSuccess() }
            ProcessScenario().use { replacement ->
                AgentRuntime(replacement.mock, reservations, deviceControl).open(id, "/replacement", "replacement-owner", DisplayPolicy.PhysicalAllowed).assertSuccess().close()
            }
            connection.close()
        }
    }

    @Test
    fun eventStreamsSupportSingleByteReadsAndZeroLengthBuffers() = runBlocking {
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            val id = UUID.randomUUID().toString()
            val connection = runtime.open(id, "/project", "owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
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
        ProcessScenario().use { process ->
            val runtime = AgentRuntime(process.mock, reservations, deviceControl)
            val id = UUID.randomUUID().toString()
            val connection = runtime.open(id, "/project", "owner", DisplayPolicy.PhysicalAllowed).assertSuccess()
            process.failWrites = true
            connection.close()
            assertEquals(emptyList<JsonObject>(), events(connection))
            assertFalse(runtime.isAccepting())
            withTimeout(5_000) { reservations.awaitAvailable(id).assertSuccess() }
        }
    }

    @Test
    fun connectionShutdownRunsOnlyOnceEvenWhenItThrows() {
        val input = ByteArrayInputStream(byteArrayOf(1))
        val output = ByteArrayOutputStream()
        val errors = ByteArrayInputStream(byteArrayOf(2))
        val calls = AtomicInteger()
        val shutdown = mockk<Closeable>()
        every { shutdown.close() } answers {
            calls.incrementAndGet()
            throw IOException("shutdown")
        }
        val connection = AgentConnection(input, output, errors, shutdown = shutdown::close)
        assertThrows(IOException::class.java) { connection.close() }
        connection.close()
        assertEquals(1, calls.get())
    }

    private suspend fun events(connection: AgentConnection): List<JsonObject> = withTimeout(5_000) {
        runInterruptible(Dispatchers.IO) {
            connection.input.bufferedReader().readLines().map { appJson.parseToJsonElement(it).jsonObject }
        }
    }

    private class ProcessScenario : AutoCloseable {
        private val eventInput = PipedInputStream(16_384)
        private val eventOutput = PipedOutputStream(eventInput)
        private val stopped = CountDownLatch(1)
        val commands = LinkedBlockingQueue<JsonObject>()
        @Volatile var failWrites = false
        private val commandOutput = run {
            val pending = ByteArrayOutputStream()
            mockk<OutputStream> {
                every { write(any<Int>()) } answers {
                    val value = firstArg<Int>()
                    synchronized(this@ProcessScenario) {
                        if (failWrites) {
                            throw IOException("pipe closed")
                        }
                        if (value == 10) {
                            commands.add(appJson.parseToJsonElement(pending.toString("UTF-8")).jsonObject)
                            pending.reset()
                        } else pending.write(value)
                    }; Unit
                }
                every { write(any<ByteArray>()) } answers { firstArg<ByteArray>().forEach { write(it.toInt() and 255) } }
                every { write(any<ByteArray>(), any(), any()) } answers {
                    val bytes = firstArg<ByteArray>(); val offset = secondArg<Int>(); val length = thirdArg<Int>()
                    for (index in offset until offset + length) write(bytes[index].toInt() and 255)
                }
                every { flush() } returns Unit
                every { close() } answers { finish() }
            }
        }

        @IgnorableReturnValue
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

        val mock: Process = mockk<Process> {
            every { inputStream } returns eventInput
            every { outputStream } returns commandOutput
            every { errorStream } returns ByteArrayInputStream(byteArrayOf())
            every { isAlive } answers { stopped.count > 0 }
            every { waitFor() } answers { stopped.await(); 0 }
            every { waitFor(any(), any()) } answers { stopped.await(firstArg(), secondArg()) }
            every { exitValue() } answers { check(stopped.count == 0L); 0 }
            every { destroy() } answers { finish() }
            every { destroyForcibly() } answers { finish(); this@ProcessScenario.mock }
        }
        override fun close() = finish()
    }
}
