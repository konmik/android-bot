package com.zoffl.mybot.settings

import android.app.Application
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.serialization.appJson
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
import com.zoffl.mybot.stateful.settings.ProviderConnectionFactory
import com.zoffl.mybot.stateful.settings.ProviderEventReader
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
            suspend fun context(): Result<ProviderContext, String> {
                resolutions++
                return Result.Failure("Project no longer exists")
            }
            assertEquals("Project no longer exists", transport.worker.execute(::context, "catalog").assertFailure())
            assertEquals(0, transport.connections)
            runCurrent()
            assertFalse(transport.worker.state.value.working)
            transport.worker.close()
            assertEquals("Provider settings are closed.", transport.worker.execute(::context, "catalog").assertFailure())
            assertEquals(1, resolutions)
        }
    }

    @Test
    fun closingWhileResolvingContextPreventsTheLateContextFromOpeningATransport() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val context = CompletableDeferred<ProviderContext>()
            val loading = async { transport.worker.execute({ Result.Success(context.await()) }, "catalog") }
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
        private val output = object : OutputStream() {
            private val frame = ByteArrayOutputStream()
            override fun write(value: Int) {
                writeFailure?.let { throw it }
                if (value == 10) {
                    check(commands.trySend(appJson.parseToJsonElement(frame.toString(Charsets.UTF_8)).jsonObject).isSuccess)
                    frame.reset()
                } else frame.write(value)
            }
        }
        val worker = ProviderWorker(catalogs, deviceControl, dispatcher, ProviderConnectionFactory { _, registered, _ ->
            connections++
            owner = registered
            Result.Success(AgentConnection(ByteArrayInputStream(byteArrayOf()), output, null) {
                closures++
                events.close()
                deviceControl.unregister(registered)
            })
        }, ProviderEventReader { _, receive ->
            for (event in events) if (!receive(event)) return@ProviderEventReader
            readerFailure?.let { throw it }
        }, waitForIdle = { awaitCancellation() })

        suspend fun execute() = worker.execute({ Result.Success(ProviderContext()) }, "catalog")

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
