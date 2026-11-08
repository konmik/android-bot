package com.zoffl.mybot.settings

import io.mockk.every

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.stateful.projects.ProjectChats

import com.zoffl.mybot.gateway.settings.ProviderIdleTimeout

import io.mockk.*
import android.app.Application
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.testDeviceControl
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.stateful.settings.ProviderWorker
import com.zoffl.mybot.stateful.settings.receive

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ProviderProtocolFailureTest {
    @Test
    fun endOfInputAndReaderFailuresReleaseThePendingRequestAndItsDeviceOwner() = runTest {
        for (failure in listOf(null, IOException(), IOException("Pipe was lost"))) {
            Transport(StandardTestDispatcher(testScheduler)).use { transport ->
                val loading = async { transport.execute() }
                transport.commands.receive()
                transport.readerFailure = failure
                transport.events.close()
                assertEquals(failure?.message ?: "Provider settings stopped.", loading.await().assertFailure())
                runCurrent()
                assertFalse(transport.worker.state.value.working)
                assertEquals(1, transport.closures)
                assertEquals("invalid_owner", transport.deviceControl.displayPolicy(transport.owner).assertFailure().code)
            }
        }
    }

    @Test
    fun malformedCatalogEventsStopRefreshingWithoutDiscardingTheLastCatalog() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val previous = ProviderCatalog(models = listOf(AvailableModel("test", "model", "Model")), refreshing = true)
            transport.catalogs.publish(previous)
            val loading = async { transport.execute() }
            transport.commands.receive()
            transport.events.send("""{"type":"catalog","data":"invalid catalog"}""")
            loading.await().assertFailure()
            assertEquals(previous.models, transport.catalogs.state.value.catalog?.models)
            assertEquals(false, transport.catalogs.state.value.catalog?.refreshing)
            assertTrue(transport.catalogs.state.value.catalog?.refreshError?.isNotBlank() == true)
            assertEquals(1, transport.closures)
        }
    }

    @Test
    fun malformedSuccessfulRepliesFailTheOperationAndAllowTheSameConnectionToRetry() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val loading = async { transport.execute() }
            val command = transport.commands.receive()
            transport.reply(command, success = true, data = JsonPrimitive("not a catalog"))
            assertEquals("Provider operation failed.", loading.await().assertFailure())
            runCurrent()
            assertFalse(transport.worker.state.value.working)
            assertEquals(0, transport.closures)
            val retry = async { transport.execute() }
            transport.reply(transport.commands.receive(), success = true)
            assertEquals(ProviderCatalog(), retry.await().assertSuccess())
            assertEquals(1, transport.connections)
        }
    }

    @Test
    fun repliesWithoutASuccessFlagOrErrorStillProvideAnActionableFailure() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            for (success in listOf<Boolean?>(null, false)) {
                val loading = async { transport.execute() }
                transport.reply(transport.commands.receive(), success)
                assertEquals("Provider operation failed.", loading.await().assertFailure())
                runCurrent()
                assertFalse(transport.worker.state.value.working)
            }
        }
    }

    @Test
    fun fatalEventsWithoutAnErrorFailTheRequestAndCloseItsConnection() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val loading = async { transport.execute() }
            transport.commands.receive()
            transport.events.send("""{"type":"fatal"}""")
            assertEquals("Provider settings stopped.", loading.await().assertFailure())
            assertEquals(1, transport.closures)
            runCurrent()
            assertFalse(transport.worker.state.value.working)
        }
    }

    @Test
    fun aContextFailureDoesNotOpenATransportAndClosingRejectsFurtherResolution() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            var resolutions = 0
            val context = mockk<ProjectChats> {
                coEvery { this@mockk.providerContext() } coAnswers {
                    resolutions++
                    Result.Failure("Project no longer exists")
                }
            }
            assertEquals("Project no longer exists", transport.worker.execute(context, "catalog").assertFailure())
            assertEquals(0, transport.connections)
            runCurrent()
            assertFalse(transport.worker.state.value.working)
            transport.worker.close()
            assertEquals("Provider settings are closed.", transport.worker.execute(context, "catalog").assertFailure())
            assertEquals(1, resolutions)
        }
    }

    @Test
    fun closingWhileResolvingContextPreventsTheLateContextFromOpeningATransport() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val context = CompletableDeferred<ProviderContext>()
            val loading = async { transport.worker.execute(mockk<ProjectChats> { coEvery { this@mockk.providerContext() } coAnswers {
                Result.Success(context.await())
            } }, "catalog") }
            runCurrent()
            assertTrue(transport.worker.state.value.working)
            transport.worker.close()
            context.complete(ProviderContext())
            assertEquals("Provider settings are closed.", loading.await().assertFailure())
            assertEquals(0, transport.connections)
            runCurrent()
            assertFalse(transport.worker.state.value.working)
            assertFalse(transport.worker.state.value.available)
        }
    }

    @Test
    fun unsolicitedAuthenticationAndUnknownEventsCannotCompleteAnotherRequest() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val loading = async { transport.execute() }
            val command = transport.commands.receive()
            for (event in listOf("{}", """{"type":"future_event"}""",
                """{"type":"auth_prompt","requestId":"old","prompt":{"id":"old"}}""",
                """{"type":"response","id":"unrelated","success":true}""")) {
                transport.events.send(event)
            }
            runCurrent()
            assertFalse(loading.isCompleted)
            transport.reply(command, true)
            loading.await().assertSuccess()
        }
    }

    @Test
    fun aWriteFailureWithoutAMessageDoesNotLeaveARequestActive() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            transport.writeFailure = IOException()
            assertEquals("Provider settings stopped.", transport.execute().assertFailure())
            runCurrent()
            assertFalse(transport.worker.state.value.working)
            transport.writeFailure = null
            val retry = async { transport.execute() }
            transport.reply(transport.commands.receive(), true)
            retry.await().assertSuccess()
            assertTrue(transport.commands.tryReceive().isFailure)
        }
    }

    private class Transport(dispatcher: CoroutineDispatcher) : AutoCloseable {
        val deviceControl = testDeviceControl(dispatcher)
        val catalogs = ProviderCatalogRepository()
        val events = Channel<String>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        var readerFailure: IOException? = null
        var writeFailure: IOException? = null
        var connections = 0
        var closures = 0
        var owner = ""
        private val frame = ByteArrayOutputStream()
        private val output = mockk<OutputStream> {
            every { write(any<Int>()) } answers {
                val value = firstArg<Int>()
                writeFailure?.let { throw it }
                if (value == 10) {
                    check(commands.trySend(appJson.parseToJsonElement(frame.toString(Charsets.UTF_8)).jsonObject).isSuccess)
                    frame.reset()
                } else frame.write(value)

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
        val worker = ProviderWorker(catalogs,
            deviceControl,
            dispatcher,
            mockk<AgentHostGateway> {
            coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                val registered = thirdArg<String>()
                connections++
            owner = registered
            Result.Success(run {
                    val commandOutput = output
                    var resourceClosed = false
                    every { events(any()) } returns flow { for (event in events) emit(appJson.parseToJsonElement(event).jsonObject); readerFailure?.let { throw it } }
                    every { send(any(), any()) } answers {
                        val frame = secondArg<JsonObject>()
                        captureResult({ it.message ?: "Provider settings stopped." }) {
                            commandOutput.write((frame.toString() + "\n").toByteArray())
                            commandOutput.flush()
                        }
                    }
                    every { close(any()) } answers {
                        if (!resourceClosed) { resourceClosed = true;
                closures++
                events.close()
                deviceControl.unregister(registered)
                Unit
             }
                        Unit
                    }
                    coEvery { awaitClosed(any()) } returns Result.Success(Unit)
                    AgentWorkerId("provider")
                })
            }
        },
            mockk<ProviderIdleTimeout> { coEvery { await() } coAnswers { val wait: suspend (Long) -> Unit = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers {
                awaitCancellation()
                Unit
            } }; wait(900_000) } })

        suspend fun execute() = worker.execute(mockk<ProjectChats> { coEvery { this@mockk.providerContext() } coAnswers {
                Result.Success(ProviderContext())
            } }, "catalog")

        suspend fun reply(command: JsonObject, success: Boolean?, data: JsonElement = appJson.encodeToJsonElement(ProviderCatalog())) {
            events.send(buildJsonObject {
                put("type", "response")
                put("id", command.getValue("id"))
                success?.let { put("success", it) }
                put("data", data)
            }.toString())
        }

        override fun close() {
            worker.close()
            events.close()
            commands.close()
        }
    }
}
