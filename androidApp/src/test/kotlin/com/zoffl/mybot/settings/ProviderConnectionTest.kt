package com.zoffl.mybot.settings

import io.mockk.*
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.SlowTest
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.util.appJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import kotlin.concurrent.thread
import com.zoffl.mybot.gateway.settings.ProviderConnection

class ProviderConnectionTest {
    @Category(SlowTest::class)
    @Test(timeout = 15_000)
    fun cancellationDuringAnotherWritePreservesQueuedFramesForTheNextWriter() = runBlocking {
        val bytes = ByteArrayOutputStream()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempting = CountDownLatch(1)
        var firstWrite = true
        val output = mockk<OutputStream> {
            every { write(any<Int>()) } answers {
                val value = firstArg<Int>()
                if (firstWrite) {
                    firstWrite = false
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                bytes.write(value)

            }
            every { flush() } just Runs
            every { close() } just Runs
            every { write(any<ByteArray>()) } answers { firstArg<ByteArray>().forEach { write(it.toInt() and 255) } }
            every { write(any<ByteArray>(), any(), any()) } answers {
                val bytes = firstArg<ByteArray>()
                val offset = secondArg<Int>()
                val count = thirdArg<Int>()
                for (index in offset until offset + count) write(bytes[index].toInt() and 255)
            }
        }
        val first = buildJsonObject { put("type", "first") }
        val cancellation = buildJsonObject { put("type", "cancel_auth"); put("requestId", "old") }
        val login = buildJsonObject { put("type", "login"); put("id", "next") }
        ProviderConnection(AgentConnection(ByteArrayInputStream(byteArrayOf()), output, null, mockk<() -> Unit> { every { this@mockk.invoke() } answers {

                Unit
            } })).use { connection ->
            val completed = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val owner = Job()
            val writer = thread(isDaemon = true) {
                try { connection.write(first).assertSuccess(); completed.complete(Unit) }
                catch (error: Throwable) { completed.completeExceptionally(error) }
            }
            var waiting: Thread? = null
            try {
                assertTrue("The first frame did not reach the output.", entered.await(5, TimeUnit.SECONDS))
                waiting = thread(isDaemon = true) {
                    attempting.countDown()
                    try {
                        connection.write(login, owner).assertSuccess()
                        cancelled.completeExceptionally(AssertionError("A cancelled writer sent a frame."))
                    } catch (_: CancellationException) { cancelled.complete(Unit) }
                    catch (error: Throwable) { cancelled.completeExceptionally(error) }
                }
                assertTrue("The next writer did not start.", attempting.await(5, TimeUnit.SECONDS))
                owner.cancel()
                connection.enqueue(cancellation).assertSuccess()
            } finally {
                owner.cancel()
                release.countDown()
                writer.join(5_000)
                waiting?.join(5_000)
                assertFalse("The first writer did not finish.", writer.isAlive)
                assertFalse("The cancelled writer did not finish.", waiting?.isAlive == true)
            }
            completed.await()
            cancelled.await()
            val written = bytes.toString("UTF-8").lineSequence().filter(String::isNotBlank)
                .map { appJson.parseToJsonElement(it).jsonObject }.toList()
            assertEquals(listOf(first), written)
            connection.write(login).assertSuccess()
            val frames = bytes.toString("UTF-8").lineSequence().filter(String::isNotBlank)
                .map { appJson.parseToJsonElement(it).jsonObject }.toList()
            assertEquals(listOf(first, cancellation, login), frames)
        }
    }

    @Test
    fun closingDropsQueuedFramesAndRejectsFurtherWrites() {
        val output = ByteArrayOutputStream()
        var closures = 0
        val connection = ProviderConnection(AgentConnection(ByteArrayInputStream(byteArrayOf()), output, null, mockk<() -> Unit> { every { this@mockk.invoke() } answers {
                closures++
                Unit
            } }))
        val command = buildJsonObject { put("type", "cancel_auth"); put("requestId", "old") }
        connection.enqueue(command).assertSuccess()
        connection.close()
        assertEquals("Provider settings are not running.", connection.enqueue(command).assertFailure())
        assertEquals("Provider settings are not running.", connection.write(command).assertFailure())
        connection.close()
        assertEquals(1, closures)
        assertEquals("", output.toString("UTF-8"))
    }

    @Test
    fun queuedCancellationPrecedesTheNextLoginAndIsNotRepeated() {
        val output = ByteArrayOutputStream()
        val cancellation = buildJsonObject { put("type", "cancel_auth"); put("requestId", "old") }
        val login = buildJsonObject { put("type", "login"); put("id", "next") }
        ProviderConnection(AgentConnection(ByteArrayInputStream(byteArrayOf()), output, null, mockk<() -> Unit> { every { this@mockk.invoke() } answers {

                Unit
            } })).use { connection ->
            connection.enqueue(cancellation).assertSuccess()
            connection.write(login).assertSuccess()
            connection.write().assertSuccess()
            val frames = output.toString("UTF-8").lineSequence().filter { it.isNotBlank() }
                .map { appJson.parseToJsonElement(it).jsonObject }.toList()
            assertEquals(listOf(cancellation, login), frames)
        }
    }

    @Test
    fun aCancelledWriterLeavesCancellationForTheNextWriter() {
        val output = ByteArrayOutputStream()
        val cancellation = buildJsonObject { put("type", "cancel_auth"); put("requestId", "old") }
        val login = buildJsonObject { put("type", "login"); put("id", "next") }
        ProviderConnection(AgentConnection(ByteArrayInputStream(byteArrayOf()), output, null, mockk<() -> Unit> { every { this@mockk.invoke() } answers {

                Unit
            } })).use { connection ->
            connection.enqueue(cancellation).assertSuccess()
            val cancelled = Job().apply { cancel() }
            assertThrows(CancellationException::class.java) { connection.write(login, cancelled).assertSuccess() }
            connection.write(login).assertSuccess()
            val frames = output.toString("UTF-8").lineSequence().filter { it.isNotBlank() }
                .map { appJson.parseToJsonElement(it).jsonObject }.toList()
            assertEquals(listOf(cancellation, login), frames)
        }
    }
}
