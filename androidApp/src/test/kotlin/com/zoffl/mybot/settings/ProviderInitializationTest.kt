package com.zoffl.mybot.settings

import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.HostCommand
import com.zoffl.mybot.gateway.runtime.HostSessionKey
import com.zoffl.mybot.gateway.runtime.hostEventEnvelope
import com.zoffl.mybot.gateway.runtime.toJsonObject
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderInitializationTest {
    private val first = AvailableModel("test", "first", "First")
    private val second = AvailableModel("test", "second", "Second")
    private val configured = ProviderCatalog(models = listOf(first), defaultModel = modelRefOf(first))

    private fun assertPartial(client: ProviderTestClient): ProviderSetupState =
        assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value).state
    private fun assertReady(client: ProviderTestClient): ProviderSessionState =
        assertIs<Readiness.Ready<ProviderSessionState>>(client.state.value).state

    @Test
    fun aPromptReplacedWhileAnAnswerReturnsCannotReceiveTheObsoleteAnswer() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val previous = AuthPrompt("secret", "Previous key")
                val replacement = AuthPrompt("secret", "Replacement key")
                val running = backgroundScope.async { client.signIn("test", "api_key").assertSuccess() }
                val command = transport.command()
                transport.prompt("previous", previous)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == previous }
                transport.prompt("replacement", replacement)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == replacement }
                client.respond("current answer").assertSuccess()
                val response = transport.command("auth_response")
                assertEquals("replacement", response.getValue("promptId").jsonPrimitive.content)
                assertEquals("current answer", response.getValue("value").jsonPrimitive.content)
                transport.respond(command, configured)
                running.await()
                assertEquals(ProviderAuthState.Idle, client.authentication.state.value)
            } finally { client.close() }
        }
    }

    @Test
    fun closingRejectsLoadsBeforeProjectionRuns() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var connections = 0
        val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                connections++
                Result.Failure("Gateway unavailable")
            }
        }
        val coordinator = ProviderSessionCoordinator(
            testDeviceControl(dispatcher),
            mockDispatchers(dispatcher),
            ProviderHostGateway(agentHost, mockDispatchers(dispatcher)),
            mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(ProviderContext()) },
            ProjectLock(mockDispatchers()),
            AppVisibility(mockDispatchers()),
        )
        val client = ProviderModelsClient(coordinator, mockDispatchers(dispatcher))
        try {
            assertEquals(Readiness.Loading, client.state.value)
            assertEquals(0, connections)
            client.close()
            assertEquals("Provider settings are closed.", client.load().assertFailure())
            runCurrent()
            assertEquals(Readiness.NotSetUp, client.state.value)
        } finally { client.close(); runCurrent() }
    }

    @Test
    fun repeatedLoadsReuseTheSuccessfulCatalogueAndConnection() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                assertEquals(Unit, initial.await())
                assertEquals(configured, assertPartial(client).catalog)
                repeat(3) { assertEquals(Unit, client.load().assertSuccess()) }
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun concurrentLoadsSurviveOneWaitersCancellation() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val abandoned = backgroundScope.async { client.load() }
                val waiting = backgroundScope.async { client.load().assertSuccess() }
                val command = transport.command()
                abandoned.cancelAndJoin()
                assertFalse(waiting.isCompleted)
                assertEquals(Readiness.Loading, client.state.value)
                transport.respond(command, configured)
                assertEquals(Unit, waiting.await())
                assertEquals(configured, assertPartial(client).catalog)
                assertEquals(Unit, client.load().assertSuccess())
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun concurrentInitialLoadsShareTheirFailureAndTheNextLoadCanRetry() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val first = backgroundScope.async { client.load().assertFailure() }
                val second = backgroundScope.async { client.load().assertFailure() }
                transport.fail(transport.command(), "Unavailable")
                assertEquals("Unavailable", first.await())
                assertEquals("Unavailable", second.await())
                assertTrue(transport.commands.tryReceive().isFailure)
                val retried = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                assertEquals(Unit, retried.await())
                assertEquals(configured, assertPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun aFailedInitialLoadCanRetryAndThenStaysCached() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                assertEquals(Readiness.Loading, client.state.value)
                val failed = backgroundScope.async { client.load().assertFailure() }
                transport.fail(transport.command(), "Unavailable")
                assertEquals("Unavailable", failed.await())
                assertNull(assertPartial(client).catalog)
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertEquals("Unavailable", assertPartial(client).error)
                val retried = backgroundScope.async { client.load().assertSuccess() }
                val retryCommand = transport.command()
                assertTrue(assertPartial(client).working)
                transport.respond(retryCommand, configured)
                assertEquals(Unit, retried.await())
                assertEquals(configured, assertPartial(client).catalog)
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertNull(assertPartial(client).error)
                assertEquals(Unit, client.load().assertSuccess())
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun emptyStartupFailureStillExplainsWhySetupIsUnavailable() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertFailure() }
                transport.fail(transport.command(), "")
                pending.await()
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertEquals("Could not load provider settings.", assertPartial(client).error)
            } finally { client.close() }
        }
    }

    @Test
    fun lateStartupFailureCannotInvalidateANewerAuthenticatedCatalog() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertFailure() }
                val command = transport.command()
                val latest = configured.copy(providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)))
                transport.catalog(latest)
                client.state.first { current ->
                    when (current) {
                        is Readiness.Ready -> current.state.catalog == latest
                        is Readiness.Partial -> current.state.catalog == latest
                        Readiness.Loading, Readiness.NotSetUp -> false
                    }
                }
                transport.fail(command, "Startup failed")
                pending.await()
                assertEquals(latest, assertReady(client).catalog)
                assertEquals(first, assertReady(client).defaultModel)
            } finally { client.close() }
        }
    }

    @Test
    fun authenticatedDefaultBecomesReadyAndLosingAuthenticationRequiresSetup() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val authenticated = configured.copy(providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)))
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), authenticated)
                initial.await()
                assertEquals(authenticated, assertReady(client).catalog)
                assertEquals(first, assertReady(client).defaultModel)
                val signedOut = authenticated.copy(providers = authenticated.providers.map { it.copy(configured = false) })
                transport.catalog(signedOut)
                client.state.first { current ->
                    when (current) {
                        is Readiness.Ready -> current.state.catalog == signedOut
                        is Readiness.Partial -> current.state.catalog == signedOut
                        Readiness.Loading, Readiness.NotSetUp -> false
                    }
                }
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertEquals(configured.models, assertPartial(client).catalog?.models)
            } finally { client.close() }
        }
    }

    @Test
    fun anEventBeforeTheLoadResponseWinsOverTheOlderResponse() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertSuccess() }
                val command = transport.command()
                val latest = configured.copy(models = listOf(first, second), defaultModel = modelRefOf(second))
                transport.catalog(latest)
                client.state.first { current ->
                    when (current) {
                        is Readiness.Ready -> current.state.catalog == latest
                        is Readiness.Partial -> current.state.catalog == latest
                        Readiness.Loading, Readiness.NotSetUp -> false
                    }
                }
                transport.respond(command, configured)
                assertEquals(Unit, pending.await())
                runCurrent()
                assertEquals(latest, assertPartial(client).catalog)
                assertEquals(Unit, client.load().assertSuccess())
            } finally { client.close() }
        }
    }

    @Test
    fun anEventBeforeTheSaveResponseWinsOverTheOlderResponse() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val saving = backgroundScope.async { client.setDefault(modelRefOf(first)).assertSuccess() }
                val command = transport.command()
                val latest = configured.copy(models = listOf(first, second), defaultModel = modelRefOf(second))
                transport.catalog(latest)
                client.state.first { current ->
                    when (current) {
                        is Readiness.Ready -> current.state.catalog == latest
                        is Readiness.Partial -> current.state.catalog == latest
                        Readiness.Loading, Readiness.NotSetUp -> false
                    }
                }
                transport.respond(command, configured)
                assertEquals(Unit, saving.await())
                assertEquals(latest, assertPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun nativeQueryResultsStayLocalAndRepeatedQueriesUseTheCache() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val query = ProviderQuery(modelSearch = "missing")
                val projected = configured.copy(models = emptyList())
                val searching = backgroundScope.async { client.query(query).assertSuccess() }
                transport.respond(transport.command(), projected)
                assertEquals(projected, searching.await())
                assertEquals(configured, assertPartial(client).catalog)
                assertEquals(projected, client.query(query).assertSuccess())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun aLateTimedOutResponseCannotCompleteTheNextRequestOrChangeItsCatalog() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val expired = backgroundScope.async { client.setDefault(modelRefOf(first)).assertFailure() }
                val expiredCommand = transport.command()
                advanceTimeBy(60_000)
                runCurrent()
                assertEquals("Provider operation timed out.", expired.await())
                val saving = backgroundScope.async { client.setDefault(modelRefOf(second)).assertSuccess() }
                val currentCommand = transport.command()
                transport.respond(expiredCommand, ProviderCatalog())
                runCurrent()
                assertFalse(saving.isCompleted)
                assertEquals(configured, assertPartial(client).catalog)
                val latest = configured.copy(models = listOf(first, second), defaultModel = modelRefOf(second))
                transport.respond(currentCommand, latest)
                saving.await()
                assertEquals(latest, assertPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun aDisconnectedInitialReplyCannotPublishItsCatalog() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertFailure() }
                transport.respond(transport.command(), configured)
                transport.fatal("Disconnected")
                assertEquals("Provider settings stopped.", initial.await())
                assertNull(assertPartial(client).catalog)
                assertFalse(assertPartial(client).working)
            } finally { client.close() }
        }
    }

    @Test
    fun aDisconnectedReplyCannotRestartCatalogRefreshing() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val refresh = backgroundScope.async { client.refresh().assertFailure() }
                val command = transport.command()
                transport.respond(command, configured.copy(refreshing = true))
                transport.fatal("Disconnected")
                assertEquals("Provider settings stopped.", refresh.await())
                assertEquals(configured, assertPartial(client).catalog)
                assertFalse(assertPartial(client).working)
            } finally { client.close() }
        }
    }

    @Test
    fun theQueryCacheUsesContextAndEvictsTheLeastRecentlyUsedEntry() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            var requestContext = ProviderContext()
            val client = transport.client(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {
                Result.Success(requestContext)
            } })
            try {
                val queries = (0..32).map { ProviderQuery(modelSearch = it.toString()) }
                suspend fun fetch(query: ProviderQuery) {
                    val pending = backgroundScope.async { client.query(query).assertSuccess() }
                    transport.respond(transport.command(), configured)
                    assertEquals(configured, pending.await())
                }
                for (query in queries.take(32)) fetch(query)
                client.query(queries.first()).assertSuccess()
                assertTrue(transport.commands.tryReceive().isFailure)
                fetch(queries.last())
                client.query(queries.first()).assertSuccess()
                assertTrue(transport.commands.tryReceive().isFailure)
                fetch(queries[1])
                requestContext = requestContext.copy(cwd = "/different")
                fetch(queries.first())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingBeforeSignInDoesNotOpenAConnection() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val running = backgroundScope.async { client.signIn("test", "api_key") }
                running.cancelAndJoin()
                assertTrue(running.isCancelled)
                assertEquals(0, transport.connections.get())
                assertEquals(ProviderAuthState.Idle, client.authentication.state.value)
            } finally { client.close() }
        }
    }

    @Test
    fun authenticationPromptsAndCancellationBelongToTheirLoginOperation() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val firstRun = backgroundScope.async { client.signIn("first", "api_key") }
                val firstCommand = transport.command()
                assertEquals("login", firstCommand["type"]?.jsonPrimitive?.content)
                val firstPrompt = AuthPrompt("secret", "First key")
                transport.prompt("first-prompt", firstPrompt)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == firstPrompt }
                firstRun.cancelAndJoin()
                firstRun.join()
                assertTrue(firstRun.isCancelled)
                val cancellation = transport.command("cancel_auth")
                assertEquals(firstCommand.getValue("id").jsonPrimitive.content, cancellation.getValue("requestId").jsonPrimitive.content)
                val secondRun = backgroundScope.async { client.signIn("second", "api_key").assertSuccess() }
                val secondCommand = transport.command("login")
                val secondPrompt = AuthPrompt("secret", "Second key")
                transport.prompt("second-prompt", secondPrompt)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == secondPrompt }
                transport.lateAuthentication(firstCommand.getValue("id").jsonPrimitive.content, "first-prompt", firstPrompt)
                transport.progress(secondCommand.getValue("id").jsonPrimitive.content, "Current login")
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.message == "Current login" }
                val active = client.authentication.state.value as ProviderAuthState.Active
                assertEquals(secondPrompt, active.prompt)
                assertNull(active.url)
                client.respond("answer").assertSuccess()
                val response = transport.command()
                assertEquals("auth_response", response.getValue("type").jsonPrimitive.content)
                assertEquals("second-prompt", response.getValue("promptId").jsonPrimitive.content)
                assertEquals("answer", response.getValue("value").jsonPrimitive.content)
                transport.respond(secondCommand, configured)
                assertEquals(Unit, secondRun.await())
                runCurrent()
                assertEquals(configured, assertPartial(client).catalog)
                assertEquals(ProviderAuthState.Idle, client.authentication.state.value)
                secondRun.cancelAndJoin()
            } finally { client.close() }
        }
    }

    @Test
    fun aFailedPromptSubmissionCanRetryWithoutReplacingANewerPrompt() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val running = backgroundScope.async { client.signIn("test", "api_key").assertSuccess() }
                val command = transport.command()
                val firstPrompt = AuthPrompt("secret", "First")
                transport.prompt("first", firstPrompt)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == firstPrompt }
                transport.onAuthResponse = {
                    transport.onAuthResponse = null
                    Result.Failure("response failed")
                }
                client.respond("first").assertFailure()
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.error == "response failed" }
                assertEquals(firstPrompt, (client.authentication.state.value as ProviderAuthState.Active).prompt)
                assertEquals("first", transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                val nextPrompt = AuthPrompt("secret", "Next")
                transport.onAuthResponse = {
                    transport.onAuthResponse = null
                    client.respond("duplicate").assertSuccess()
                    transport.prompt("next", nextPrompt)
                    runCurrent()
                    Result.Failure("another failure")
                }
                client.respond("retry").assertFailure()
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == nextPrompt }
                runCurrent()
                val active = client.authentication.state.value as ProviderAuthState.Active
                assertEquals(nextPrompt, active.prompt)
                assertNull(active.error)
                assertFalse(active.submitting)
                assertEquals("first", transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                assertTrue(transport.commands.tryReceive().isFailure)
                client.respond("answer").assertSuccess()
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == null }
                assertNull((client.authentication.state.value as ProviderAuthState.Active).prompt)
                assertEquals("next", transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                transport.respond(command, configured)
                running.await()
            } finally { client.close() }
        }
    }

    @Test
    fun aRejectedConcurrentLoginCannotCancelTheActiveLogin() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.signIn("first", "api_key").assertSuccess() }
                val command = transport.command()
                client.signIn("second", "api_key").assertFailure()
                val prompt = AuthPrompt("secret", "Key")
                transport.prompt("active-prompt", prompt)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == prompt }
                assertTrue(client.authentication.state.value is ProviderAuthState.Active)
                assertTrue(transport.commands.tryReceive().isFailure)
                transport.respond(command, configured)
                assertEquals(Unit, pending.await())
                runCurrent()
                assertEquals(configured, assertPartial(client).catalog)
                pending.cancelAndJoin()
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingALoginWaitingBehindAnotherRequestSendsNoLoginCommand() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                val command = transport.command()
                val running = backgroundScope.async { client.signIn("test", "api_key") }
                runCurrent()
                running.cancelAndJoin()
                runCurrent()
                assertTrue(running.isCancelled)
                assertEquals(ProviderAuthState.Idle, client.authentication.state.value)
                assertTrue(transport.commands.tryReceive().isFailure)
                transport.respond(command, configured)
                initial.await()
                assertEquals(configured, assertPartial(client).catalog)
                assertFalse(assertPartial(client).working)
            } finally { client.close() }
        }
    }

    @Test
    fun aCancelledIdleCallbackCannotCloseTheConnectionOwnedByANewerTimer() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                val refreshing = backgroundScope.async { client.refresh().assertSuccess() }
                val command = transport.command()
                transport.respond(command, configured)
                refreshing.await()
                runCurrent()
                advanceTimeBy(1)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(1, transport.closures.get())
                assertEquals(configured, assertPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun cachedWorkCompletedBeforeIdleCollectionResetsTheDeadline() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val query = ProviderQuery(modelSearch = "cached")
                val firstQuery = backgroundScope.async { client.query(query).assertSuccess() }
                transport.respond(transport.command(), configured)
                firstQuery.await()
                runCurrent()
                advanceTimeBy(899_999)
                assertEquals(configured, client.query(query).assertSuccess())
                assertFalse(assertPartial(client).working)
                assertTrue(transport.commands.tryReceive().isFailure)
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    @Test
    fun briefVisibilityChangesBeforeIdleCollectionResetTheDeadline() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                client.setUiVisible(true)
                client.setUiVisible(false)
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    @Test
    fun briefCatalogRefreshBeforeIdleCollectionResetsTheDeadline() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                transport.catalog(configured.copy(refreshing = true))
                transport.catalog(configured)
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    @Test
    fun anExpiredIdleCandidateCannotCloseAfterVisibilityChangesAtTheDeadline() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                client.setUiVisible(true)
                advanceTimeBy(1)
                runCurrent()
                assertEquals(0, transport.closures.get())
                client.setUiVisible(false)
                runCurrent()
                advanceTimeBy(900_000)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    @Test
    fun unansweredRequestsFinishExactlyAtTheVirtualTimeout() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertFailure() }
                assertEquals("get_catalog", transport.command().getValue("type").jsonPrimitive.content)
                advanceTimeBy(59_999)
                runCurrent()
                assertFalse(pending.isCompleted)
                assertEquals(Readiness.Loading, client.state.value)
                advanceTimeBy(1)
                assertFalse(pending.isCompleted)
                runCurrent()
                assertEquals("Provider operation timed out.", pending.await())
                assertFalse(assertPartial(client).working)
            } finally { client.close() }
        }
    }

    @Test
    fun resolvingACommandContextKeepsTheHiddenWorkerActive() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            var contextWaiter: CompletableDeferred<ProviderContext>? = null
            val client = transport.client(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {
                Result.Success(contextWaiter?.await() ?: ProviderContext())
            } })
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                contextWaiter = CompletableDeferred()
                val query = backgroundScope.async { client.query(ProviderQuery(modelSearch = "waiting")).assertSuccess() }
                client.state.first { current -> current is Readiness.Partial && current.state.working }
                advanceTimeBy(900_000)
                runCurrent()
                assertEquals(0, transport.closures.get())
                contextWaiter.complete(ProviderContext())
                transport.respond(transport.command(), configured)
                assertEquals(configured, query.await())
            } finally { client.close() }
        }
    }

    @Test
    fun anIdleConnectionClosesExactlyAfterFifteenVirtualMinutes() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                assertEquals(0, transport.closures.get())
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    @Test
    fun creatingAndClosingAWorkerDoesNotOpenATransportOrStartAnIdleWait() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            runCurrent()
            client.setUiVisible(true)
            client.setUiVisible(false)
            advanceTimeBy(900_000)
            runCurrent()
            assertEquals(0, transport.connections.get())
            client.close()
            runCurrent()
            assertEquals(Readiness.NotSetUp, client.state.value)
            assertEquals(0, transport.closures.get())
        }
    }

    @Test
    fun closingTheWorkerCancelsItsCurrentIdleWaitAndReleasesTheTransportOnce() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(100_000)
                client.close()
                runCurrent()
                assertEquals(1, transport.closures.get())
                assertEquals(Readiness.NotSetUp, client.state.value)
                advanceTimeBy(900_000)
                runCurrent()
            } finally { client.close() }
            assertEquals(1, transport.closures.get())
        }
    }

    @Test
    fun aSuccessfulPromptSubmissionCannotClearANewerNativePrompt() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val running = backgroundScope.async { client.signIn("test", "api_key").assertSuccess() }
                val command = transport.command()
                val firstPrompt = AuthPrompt("secret", "First")
                transport.prompt("first", firstPrompt)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == firstPrompt }
                val nextPrompt = AuthPrompt("secret", "Next")
                transport.onAuthResponse = {
                    transport.onAuthResponse = null
                    transport.prompt("next", nextPrompt)
                    Result.Success(Unit)
                }
                client.respond("first answer").assertSuccess()
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == nextPrompt }
                runCurrent()
                val active = client.authentication.state.value as ProviderAuthState.Active
                assertEquals(nextPrompt, active.prompt)
                assertFalse(active.submitting)
                assertEquals("first", transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                client.respond("next answer").assertSuccess()
                assertEquals("next", transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                transport.respond(command, configured)
                running.await()
            } finally { client.close() }
        }
    }

    @Test
    fun repeatedHiddenVisibilityNotificationsDoNotExtendTheIdleDeadline() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                client.setUiVisible(false)
                client.setUiVisible(false)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    private class Transport(private val ioDispatcher: CoroutineDispatcher) : Closeable {
        private val deviceControl = testDeviceControl(ioDispatcher)
        @Volatile private var loginId: String? = null
        private val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val connections = AtomicInteger()
        val closures = AtomicInteger()
        var onAuthResponse: (() -> Result<Unit, String>)? = null
        private var nextKey = 0L

        fun client(
            context: suspend () -> Result<ProviderContext, String> = { Result.Success(ProviderContext()) },
        ): ProviderTestClient {
            val agentHost = mockk<AgentHostGateway> {
                coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                    connections.incrementAndGet()
                    var resourceClosed = false
                    val worker = HostSessionKey(++nextKey)
                    every { events(worker) } returns events.receiveAsFlow().map { it.map(::hostEventEnvelope) }
                    every { send(worker, any()) } answers {
                        val frame = secondArg<HostCommand<*>>().toJsonObject()
                        val type = frame["type"]?.jsonPrimitive?.content
                        if (type == "login") loginId = frame.getValue("id").jsonPrimitive.content
                        check(commands.trySend(frame).isSuccess)
                        if (type == "auth_response") onAuthResponse?.invoke() ?: Result.Success(Unit)
                        else Result.Success(Unit)
                    }
                    every { closeSession(worker) } answers {
                        if (!resourceClosed) {
                            resourceClosed = true
                            closures.incrementAndGet()
                            events.close()
                        }
                        Unit
                    }
                    coEvery { awaitClosed(worker) } returns Result.Success(Unit)
                    Result.Success(worker)
                }
            }
            return ProviderTestClient(
                context,
                deviceControl = deviceControl,
                ioDispatcher = ioDispatcher,
                host = ProviderHostGateway(agentHost, mockDispatchers(ioDispatcher)),
            )
        }

        suspend fun command(type: String? = null): JsonObject {
            while (true) {
                val command = commands.receive()
                if (type == null || command.getValue("type").jsonPrimitive.content == type) return command
                assertEquals("cancel_auth", command.getValue("type").jsonPrimitive.content)
            }
        }

        fun respond(command: JsonObject, catalog: ProviderCatalog) = event(buildJsonObject {
            put("type", "response")
            put("id", command.getValue("id").jsonPrimitive.content)
            put("success", true)
            put("data", catalog.toWireJson())
        })

        fun fail(command: JsonObject, message: String) = event(buildJsonObject {
            put("type", "response")
            put("id", command.getValue("id").jsonPrimitive.content)
            put("success", false)
            put("error", message)
        })

        fun fatal(message: String) = event(buildJsonObject {
            put("type", "fatal")
            put("error", message)
        })

        fun catalog(catalog: ProviderCatalog) = event(buildJsonObject {
            put("type", "catalog")
            put("data", catalog.toWireJson())
        })

        fun prompt(id: String, prompt: AuthPrompt) = event(buildJsonObject {
            put("type", "auth_prompt")
            put("prompt", prompt.toWireJson(id))
        })

        fun lateAuthentication(requestId: String, promptId: String, prompt: AuthPrompt) {
            event(buildJsonObject {
                put("type", "auth_prompt")
                put("requestId", requestId)
                put("prompt", prompt.toWireJson(promptId))
            })
            event(buildJsonObject {
                put("type", "auth_event")
                put("requestId", requestId)
                put("event", buildJsonObject { put("url", "https://previous.example"); put("message", "Previous login") })
            })
        }

        fun progress(requestId: String, message: String) = event(buildJsonObject {
            put("type", "auth_event")
            put("requestId", requestId)
            put("event", buildJsonObject { put("message", message) })
        })

        private fun event(value: JsonObject) {
            val tagged = if (value["type"]?.jsonPrimitive?.content?.startsWith("auth_") == true && "requestId" !in value)
                JsonObject(value + ("requestId" to JsonPrimitive(requireNotNull(loginId)))) else value
            check(events.trySend(Result.Success(tagged)).isSuccess)
        }

        override fun close() { events.close(); commands.close() }
    }
}
