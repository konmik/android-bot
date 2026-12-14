package com.zoffl.mybot.settings

import android.app.Application
import com.zoffl.mybot.fixtures.decodeProviderFrames
import com.zoffl.mybot.gateway.runtime.AgentSessionId
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.gateway.settings.ProviderIdleTimeout
import com.zoffl.mybot.gateway.settings.ProviderOperation
import com.zoffl.mybot.gateway.settings.encodeProviderCommand
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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
                assertFalse(transport.working())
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
            runCurrent()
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
            assertFalse(transport.working())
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
                assertFalse(transport.working())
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
            assertFalse(transport.working())
        }
    }

    @Test
    fun aContextFailureDoesNotOpenATransportAndClosingRejectsFurtherResolution() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            var resolutions = 0
            coEvery { transport.sessions.providerContext() } coAnswers {
                resolutions++
                Result.Failure("Project no longer exists")
            }
            assertEquals("Project no longer exists", transport.execute().assertFailure())
            assertEquals(0, transport.connections)
            runCurrent()
            assertFalse(transport.working())
            transport.client.close()
            assertEquals("Provider settings are closed.", transport.execute().assertFailure())
            assertEquals(1, resolutions)
        }
    }

    @Test
    fun closingWhileResolvingContextPreventsTheLateContextFromOpeningATransport() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val context = CompletableDeferred<ProviderContext>()
            coEvery { transport.sessions.providerContext() } coAnswers { Result.Success(context.await()) }
            transport.catalogs.publish(ProviderCatalog())
            val loading = async { transport.execute() }
            runCurrent()
            assertTrue(transport.working())
            transport.client.close()
            context.complete(ProviderContext())
            assertEquals("Provider settings are closed.", loading.await().assertFailure())
            assertEquals(0, transport.connections)
            runCurrent()
            assertFalse(transport.working())
            assertEquals(Readiness.NotSetUp, transport.client.state.value)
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
            assertFalse(transport.working())
            transport.writeFailure = null
            val retry = async { transport.execute() }
            transport.reply(transport.commands.receive(), true)
            retry.await().assertSuccess()
            assertTrue(transport.commands.tryReceive().isFailure)
        }
    }

    private class Transport(dispatcher: CoroutineDispatcher) : Closeable {
        val deviceControl = testDeviceControl(dispatcher)
        val catalogs = ProviderCatalogRepository()
        val events = Channel<String>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        var readerFailure: IOException? = null
        var writeFailure: IOException? = null
        var connections = 0
        var closures = 0
        var owner = ""
        val sessions = mockk<ProjectChats> {
            coEvery { providerContext() } returns Result.Success(ProviderContext())
        }
        val gateway = ProviderGateway(
            deviceControl,
            dispatcher,
            mockk<ProviderHostGateway> {
                coEvery { open(any(), any(), any(), any()) } coAnswers {
                    val registered = thirdArg<String>()
                    connections++
                    owner = registered
                    val worker = AgentSessionId("provider")
                    every { events(worker) } returns flow {
                        for (event in events) emit(appJson.parseToJsonElement(event).jsonObject)
                        readerFailure?.let { throw it }
                    }.decodeProviderFrames()
                    every { send(worker, any()) } answers {
                        if (writeFailure != null) Result.Failure(writeFailure?.message ?: "Provider settings stopped.")
                        else {
                            check(commands.trySend(encodeProviderCommand(secondArg())).isSuccess)
                            Result.Success(Unit)
                        }
                    }
                    every { close(worker) } answers {
                        closures++
                        events.close()
                        Unit
                    }
                    coEvery { awaitClosed(worker) } returns Result.Success(Unit)
                    Result.Success(worker)
                }
            },
            mockk<ProviderIdleTimeout> { coEvery { await() } coAnswers { awaitCancellation() } },
            sessions,
            ProjectLock(),
            AppVisibility(),
        )
        val client = ProviderModelsClient(catalogs, gateway, ProviderCatalogCommands(gateway, catalogs), dispatcher)

        fun working(): Boolean = when (val current = client.state.value) {
            is Readiness.Ready -> current.state.working
            is Readiness.Partial -> current.state.working
            Readiness.Loading, Readiness.NotSetUp -> false
        }

        suspend fun execute() = gateway.execute(ProviderOperation.GetCatalog).map { it.catalog }

        suspend fun reply(command: JsonObject, success: Boolean?, data: JsonElement = appJson.encodeToJsonElement(ProviderCatalog())) {
            events.send(buildJsonObject {
                put("type", "response")
                put("id", command.getValue("id"))
                success?.let { put("success", it) }
                put("data", data)
            }.toString())
        }

        override fun close() {
            client.close()
            events.close()
            commands.close()
        }
    }
}
