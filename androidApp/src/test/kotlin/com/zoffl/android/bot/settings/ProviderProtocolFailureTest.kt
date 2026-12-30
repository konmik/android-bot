package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.working
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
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
    private suspend fun withTransport(dispatcher: CoroutineDispatcher, block: suspend (Transport) -> Unit) {
        val transport = Transport(dispatcher)
        try {
            block(transport)
        } finally {
            transport.close()
        }
    }

    @Test
    fun endOfInputAndReaderFailuresReleaseThePendingRequestAndItsDeviceOwner() = runTest {
        for (failure in listOf(null, IOException(), IOException("Pipe was lost"))) {
            withTransport(StandardTestDispatcher(testScheduler)) { transport ->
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
        withTransport(StandardTestDispatcher(testScheduler)) { transport ->
            val previous = ProviderCatalog(models = listOf(AvailableModel("test", "model", "Model")), refreshing = true)
            val initial = async { transport.execute() }
            transport.reply(transport.commands.receive(), success = true, data = previous.toWireJson())
            initial.await().assertSuccess()
            runCurrent()
            val loading = async { transport.execute() }
            transport.commands.receive()
            transport.events.send("""{"type":"catalog","data":"invalid catalog"}""")
            loading.await().assertFailure()
            runCurrent()
            val catalog = assertIs<ProviderSetupState.NeedsDefault>((transport.client.state.value as Readiness.Partial<ProviderSetupState>).state).catalog
            assertEquals(previous.models, catalog.models)
            assertEquals(false, catalog.refreshing)
            assertTrue(catalog.refreshError?.isNotBlank() == true)
            assertEquals(1, transport.closures)
        }
    }

    @Test
    fun malformedSuccessfulRepliesFailTheOperationAndAllowTheSameConnectionToRetry() = runTest {
        withTransport(StandardTestDispatcher(testScheduler)) { transport ->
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
        withTransport(StandardTestDispatcher(testScheduler)) { transport ->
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
        withTransport(StandardTestDispatcher(testScheduler)) { transport ->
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
        withTransport(StandardTestDispatcher(testScheduler)) { transport ->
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
        withTransport(StandardTestDispatcher(testScheduler)) { transport ->
            val context = CompletableDeferred<ProviderContext>()
            val first = async { transport.execute() }
            transport.reply(transport.commands.receive(), success = true)
            first.await().assertSuccess()
            runCurrent()
            transport.connections = 0
            coEvery { transport.sessions.providerContext() } coAnswers { Result.Success(context.await()) }
            val loading = async { transport.execute() }
            runCurrent()
            assertTrue(transport.working())
            val closing = async { transport.client.close() }
            runCurrent()
            context.complete(ProviderContext())
            closing.await()
            assertEquals("Provider settings are closed.", loading.await().assertFailure())
            assertEquals(0, transport.connections)
            runCurrent()
            assertFalse(transport.working())
            assertEquals(Readiness.NotSetUp, transport.client.state.value)
        }
    }

    @Test
    fun unsolicitedAuthenticationAndUnknownEventsCannotCompleteAnotherRequest() = runTest {
        withTransport(StandardTestDispatcher(testScheduler)) { transport ->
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
        withTransport(StandardTestDispatcher(testScheduler)) { transport ->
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

    private class Transport(dispatcher: CoroutineDispatcher) {
        val deviceControl = testDeviceControl(dispatcher)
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
        private var nextKey = 0L
        private val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                connections++
                owner = thirdArg()
                val worker = HostSessionKey(++nextKey)
                every { events(worker) } returns flow {
                    for (event in events) emit(Result.Success(hostEventEnvelope(event)))
                    readerFailure?.let { throw it }
                }
                every { send(worker, any()) } answers {
                    if (writeFailure != null) Result.Failure(writeFailure?.message ?: "Provider settings stopped.")
                    else {
                        check(commands.trySend(secondArg<HostCommand<*>>().toJsonObject()).isSuccess)
                        Result.Success(Unit)
                    }
                }
                every { closeSession(worker) } answers {
                    closures++
                    events.close()
                    Unit
                }
                coEvery { awaitClosed(worker) } returns Result.Success(Unit)
                Result.Success(worker)
            }
        }
        private val providerHost = ProviderHostGateway(agentHost, mockDispatchers(dispatcher))
        val coordinator = ProviderSessionCoordinator(
            deviceControl,
            mockDispatchers(dispatcher),
            providerHost,
            sessions,
            ProjectLock(mockDispatchers()),
            AppVisibility(mockDispatchers()),
        )
        val client = ProviderModelsClient(
            coordinator,
            mockDispatchers(io = dispatcher, main = Dispatchers.Unconfined, mainImmediate = Dispatchers.Unconfined),
        )

        fun working(): Boolean = when (val current = client.state.value) {
            is Readiness.Ready -> current.state.working
            is Readiness.Partial -> current.state.working
            Readiness.Loading, Readiness.NotSetUp -> false
        }

        suspend fun execute() = coordinator.setDefault(ModelRef("test", "model"))

        suspend fun reply(command: JsonObject, success: Boolean?, data: JsonElement = ProviderCatalog().toWireJson()) {
            events.send(buildJsonObject {
                put("type", "response")
                put("id", command.getValue("id"))
                success?.let { put("success", it) }
                put("data", data)
            }.toString())
        }

        suspend fun close() {
            client.close()
            events.close()
            commands.close()
        }
    }
}
