package com.zoffl.mybot.settings

import io.mockk.every

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.gateway.settings.ProviderIdleTimeout

import com.zoffl.mybot.stateful.projects.ProjectChats

import io.mockk.*
import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.util.appJson
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.IOException
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonPrimitive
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
import kotlin.test.assertIs
import kotlin.coroutines.resume
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.AuthenticationInteraction
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderWorker
import com.zoffl.mybot.stateful.settings.receive

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderInitializationTest {
    private val first = AvailableModel("test", "first", "First")
    private val second = AvailableModel("test", "second", "Second")
    private val configured = ProviderCatalog(models = listOf(first), defaultModel = first.ref)

    private fun assertPartial(client: ProviderTestClient): ProviderSetupState =
        assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value).state
    private fun assertReady(client: ProviderTestClient): ProviderSessionState =
        assertIs<Readiness.Ready<ProviderSessionState>>(client.state.value).state

    @Test
    fun aPromptReplacedWhileAnAnswerReturnsCannotReceiveTheObsoleteAnswer() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val login = TestAuthentication()
                val previous = AuthPrompt("previous", "secret", "Previous key")
                val replacement = AuthPrompt("replacement", "secret", "Replacement key")
                val interaction = mockk<AuthenticationInteraction> {
                    every { onStateChanged(any()) } answers { login.interaction.onStateChanged(firstArg()) }
                    coEvery { requestAnswer(any()) } coAnswers {
                        val prompt = firstArg<AuthPrompt>()
                        if (prompt.id != previous.id) login.interaction.requestAnswer(prompt)
                        else {
                            transport.immediatePrompt(replacement)
                            "obsolete answer"
                        }
                    }
                }
                val running = backgroundScope.async { client.signIn("test", "api_key", interaction).assertSuccess() }
                val command = transport.command()
                transport.prompt(previous)
                login.state.first { it.prompt == replacement }
                runCurrent()
                assertTrue(transport.commands.tryReceive().isFailure)
                login.respond(replacement.id, "current answer").assertSuccess()
                val response = transport.command("auth_response")
                assertEquals(replacement.id, response.getValue("promptId").jsonPrimitive.content)
                assertEquals("current answer", response.getValue("value").jsonPrimitive.content)
                transport.respond(command, configured)
                running.await()
                assertNull(login.state.value.prompt)
                assertFalse(login.state.value.running)
            } finally { client.close() }
        }
    }

    @Test
    fun cachedCatalogueIsPublishedInitiallyAndClosingRejectsLoadsBeforeProjectionRuns() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val catalogs = ProviderCatalogRepository().apply { publish(configured) }
        var connections = 0
        val worker = ProviderWorker(catalogs,
            testDeviceControl(dispatcher),
            dispatcher,
            mockk<AgentHostGateway> {
            coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {

                connections++; Result.Failure("Gateway unavailable")
            }
        },
            mockk<ProviderIdleTimeout> { coEvery { await() } coAnswers { val wait: suspend (Long) -> Unit = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers {
                awaitCancellation()
                Unit
            } }; wait(900_000) } })
        val client = ProviderModelsClient(catalogs, worker,
            ProviderCatalogCommands(mockk<ProjectChats> { coEvery { this@mockk.providerContext() } coAnswers {
                Result.Success(ProviderContext())
            } }, worker), dispatcher)
        try {
            assertEquals(configured, assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value).state.catalog)
            assertEquals(0, connections)
            client.close()
            assertEquals("Provider settings are closed.", client.load().assertFailure())
            runCurrent()
            assertEquals(Readiness.NotSetUp, client.state.value)
            assertFalse(worker.state.value.available)
            assertFalse(worker.state.value.working)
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
                assertEquals(Readiness.Loading, client.state.value)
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
                val latest = configured.copy(models = listOf(first, second), defaultModel = second.ref)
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
                val saving = backgroundScope.async { client.setDefault(first.ref).assertSuccess() }
                val command = transport.command()
                val latest = configured.copy(models = listOf(first, second), defaultModel = second.ref)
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
                val expired = backgroundScope.async { client.setDefault(first.ref).assertFailure() }
                val expiredCommand = transport.command()
                advanceTimeBy(60_000)
                runCurrent()
                assertEquals("Provider operation timed out.", expired.await())
                val saving = backgroundScope.async { client.setDefault(second.ref).assertSuccess() }
                val currentCommand = transport.command()
                transport.respond(expiredCommand, ProviderCatalog())
                runCurrent()
                assertFalse(saving.isCompleted)
                assertEquals(configured, assertPartial(client).catalog)
                val latest = configured.copy(models = listOf(first, second), defaultModel = second.ref)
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
                val login = TestAuthentication()
                val running = backgroundScope.async { client.signIn("test", "api_key", login.interaction) }
                running.cancelAndJoin()
                assertTrue(running.isCancelled)
                assertEquals(0, transport.connections.get())
                assertFalse(login.state.value.running)
                assertNull(login.state.value.prompt)
            } finally { client.close() }
        }
    }

    @Test
    fun authenticationPromptsAndCancellationBelongToTheirLoginOperation() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val firstLogin = TestAuthentication()
                val firstRun = backgroundScope.async { client.signIn("first", "api_key", firstLogin.interaction) }
                val firstCommand = transport.command()
                assertEquals("login", firstCommand["type"]?.jsonPrimitive?.content)
                val firstPrompt = AuthPrompt("first-prompt", "secret", "First key")
                transport.prompt(firstPrompt)
                firstLogin.state.first { it.prompt == firstPrompt }
                firstRun.cancelAndJoin()
                firstRun.join()
                assertTrue(firstRun.isCancelled)
                val cancellation = transport.command("cancel_auth")
                assertEquals(firstCommand.getValue("id").jsonPrimitive.content, cancellation.getValue("requestId").jsonPrimitive.content)
                val secondLogin = TestAuthentication()
                val secondRun = backgroundScope.async { client.signIn("second", "api_key", secondLogin.interaction).assertSuccess() }
                val secondCommand = transport.command("login")
                val secondPrompt = AuthPrompt("second-prompt", "secret", "Second key")
                transport.prompt(secondPrompt)
                secondLogin.state.first { it.prompt == secondPrompt }
                transport.lateAuthentication(firstCommand.getValue("id").jsonPrimitive.content, firstPrompt)
                transport.progress(secondCommand.getValue("id").jsonPrimitive.content, "Current login")
                secondLogin.state.first { it.message == "Current login" }
                assertEquals(secondPrompt, secondLogin.state.value.prompt)
                assertNull(secondLogin.state.value.url)
                assertNull(firstLogin.state.value.prompt)
                firstLogin.respond(secondPrompt.id, "wrong operation").assertSuccess()
                secondLogin.respond(firstPrompt.id, "stale prompt").assertSuccess()
                assertTrue(transport.commands.tryReceive().isFailure)
                secondLogin.respond(secondPrompt.id, "answer").assertSuccess()
                val response = transport.command()
                assertEquals("auth_response", response.getValue("type").jsonPrimitive.content)
                assertEquals(secondPrompt.id, response.getValue("promptId").jsonPrimitive.content)
                assertEquals("answer", response.getValue("value").jsonPrimitive.content)
                transport.respond(secondCommand, configured)
                assertEquals(Unit, secondRun.await())
                runCurrent()
                assertEquals(configured, assertPartial(client).catalog)
                assertFalse(secondLogin.state.value.running)
                assertNull(secondLogin.state.value.prompt)
                secondRun.cancelAndJoin()
            } finally { client.close() }
        }
    }

    @Test
    fun aFailedPromptSubmissionCanRetryWithoutReplacingANewerPrompt() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val login = TestAuthentication()
                val running = backgroundScope.async { client.signIn("test", "api_key", login.interaction).assertSuccess() }
                val command = transport.command()
                val firstPrompt = AuthPrompt("first", "secret", "First")
                transport.prompt(firstPrompt)
                login.state.first { it.prompt == firstPrompt }
                transport.onAuthResponse = {
                    transport.onAuthResponse = null
                    throw IOException("response failed")
                }
                login.respond(firstPrompt.id, "first").assertSuccess()
                login.state.first { it.error == "response failed" }
                assertEquals(firstPrompt, login.state.value.prompt)
                assertEquals(firstPrompt.id, transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                val nextPrompt = AuthPrompt("next", "secret", "Next")
                transport.onAuthResponse = {
                    transport.onAuthResponse = null
                    login.respond(firstPrompt.id, "duplicate").assertSuccess()
                    transport.immediatePrompt(nextPrompt)
                    throw IOException("another failure")
                }
                login.respond(firstPrompt.id, "retry").assertSuccess()
                login.state.first { it.error == "another failure" }
                assertEquals(nextPrompt, login.state.value.prompt)
                assertEquals(firstPrompt.id, transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                assertTrue(transport.commands.tryReceive().isFailure)
                login.respond(nextPrompt.id, "answer").assertSuccess()
                login.state.first { it.prompt == null }
                assertNull(login.state.value.prompt)
                assertEquals(nextPrompt.id, transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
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
                val active = TestAuthentication()
                val pending = backgroundScope.async { client.signIn("first", "api_key", active.interaction).assertSuccess() }
                val command = transport.command()
                val rejected = TestAuthentication()
                client.signIn("second", "api_key", rejected.interaction).assertFailure()
                val prompt = AuthPrompt("active-prompt", "secret", "Key")
                transport.prompt(prompt)
                active.state.first { it.prompt == prompt }
                assertTrue(active.state.value.running)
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
                val login = TestAuthentication()
                val running = backgroundScope.async { client.signIn("test", "api_key", login.interaction) }
                runCurrent()
                running.cancelAndJoin()
                runCurrent()
                assertTrue(running.isCancelled)
                assertFalse(login.state.value.running)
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
            val waits = Channel<CancellableContinuation<Unit>>(Channel.UNLIMITED)
            val client = transport.client { suspendCancellableCoroutine { check(waits.trySend(it).isSuccess) } }
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val obsolete = waits.receive()
                val refreshing = backgroundScope.async { client.refresh().assertSuccess() }
                val command = transport.command()
                transport.respond(command, configured)
                refreshing.await()
                val current = waits.receive()
                obsolete.resume(Unit)
                runCurrent()
                assertEquals(0, transport.closures.get())
                current.resume(Unit)
                runCurrent()
                assertEquals(1, transport.closures.get())
                assertEquals(configured, assertPartial(client).catalog)
            } finally { client.close(); waits.close() }
        }
    }

    @Test
    fun cachedWorkCompletedBeforeIdleCollectionResetsTheDeadline() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client { delay(it) }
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
                assertFalse(client.worker.state.value.working)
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
            val client = transport.client { delay(it) }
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
            val client = transport.client { delay(it) }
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
            val waits = Channel<CancellableContinuation<Unit>>(Channel.UNLIMITED)
            var showUiOnExpiry = true
            lateinit var client: ProviderTestClient
            client = transport.client {
                suspendCancellableCoroutine { check(waits.trySend(it).isSuccess) }
                if (showUiOnExpiry) client.setUiVisible(true)
            }
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val expired = waits.receive()
                expired.resume(Unit)
                runCurrent()
                assertEquals(0, transport.closures.get())
                showUiOnExpiry = false
                client.setUiVisible(false)
                runCurrent()
                waits.receive().resume(Unit)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close(); waits.close() }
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
            } }, waitForIdle = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers {
                val it = firstArg<Long>()
                delay(it)
                Unit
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
            val client = transport.client { delay(it) }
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
            var waits = 0
            val client = transport.client { waits++; awaitCancellation() }
            runCurrent()
            client.setUiVisible(true)
            client.setUiVisible(false)
            runCurrent()
            assertEquals(0, transport.connections.get())
            assertEquals(0, waits)
            client.close()
            runCurrent()
            assertFalse(client.worker.state.value.available)
            assertEquals(0, transport.closures.get())
        }
    }

    @Test
    fun closingTheWorkerCancelsItsCurrentIdleWaitAndReleasesTheTransportOnce() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val client = transport.client {
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                started.await()
                client.close()
                runCurrent()
                assertTrue(cancelled.isCompleted)
                assertEquals(1, transport.closures.get())
                assertFalse(client.worker.state.value.available)
            } finally { client.close() }
            assertEquals(1, transport.closures.get())
        }
    }

    @Test
    fun aSuccessfulPromptSubmissionCannotClearANewerNativePrompt() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val login = TestAuthentication()
                val running = backgroundScope.async { client.signIn("test", "api_key", login.interaction).assertSuccess() }
                val command = transport.command()
                val firstPrompt = AuthPrompt("first", "secret", "First")
                transport.prompt(firstPrompt)
                login.state.first { it.prompt == firstPrompt }
                val nextPrompt = AuthPrompt("next", "secret", "Next")
                transport.onAuthResponse = {
                    transport.onAuthResponse = null
                    transport.immediatePrompt(nextPrompt)
                }
                login.respond(firstPrompt.id, "first answer").assertSuccess()
                login.state.first { it.prompt == nextPrompt }
                runCurrent()
                assertEquals(nextPrompt, login.state.value.prompt)
                assertNull(login.state.value.submission)
                assertEquals(firstPrompt.id, transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                login.respond(firstPrompt.id, "stale answer").assertSuccess()
                runCurrent()
                assertTrue(transport.commands.tryReceive().isFailure)
                login.respond(nextPrompt.id, "next answer").assertSuccess()
                assertEquals(nextPrompt.id, transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                transport.respond(command, configured)
                running.await()
            } finally { client.close() }
        }
    }

    @Test
    fun repeatedHiddenVisibilityNotificationsDoNotExtendTheIdleDeadline() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client { delay(it) }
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

    private class Transport(private val ioDispatcher: CoroutineDispatcher) : AutoCloseable {
        private val deviceControl = testDeviceControl(ioDispatcher)
        @Volatile private var loginId: String? = null
        private val input = ByteArrayInputStream(byteArrayOf())
        private val events = Channel<String>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val connections = AtomicInteger()
        val closures = AtomicInteger()
        var onAuthResponse: (() -> Unit)? = null
        private var eventCallback: ((String) -> Boolean)? = null
        private val pending = ByteArrayOutputStream()
        private var lastType: String? = null
        private val output = mockk<OutputStream> {
            every { flush() } answers {
                if (lastType == "auth_response") onAuthResponse?.invoke()

            }
            every { write(any<Int>()) } answers {
                val value = firstArg<Int>()
                if (value == 10) {
                    val command = appJson.parseToJsonElement(pending.toString("UTF-8")).jsonObject
                    lastType = command["type"]?.jsonPrimitive?.content
                    if (lastType == "login") loginId = command.getValue("id").jsonPrimitive.content
                    pending.reset()
                    check(commands.trySend(command).isSuccess)
                } else pending.write(value)

            }
            every { close() } just Runs
            every { write(any<ByteArray>()) } answers { firstArg<ByteArray>().forEach { write(it.toInt() and 255) } }
            every { write(any<ByteArray>(), any(), any()) } answers {
                val bytes = firstArg<ByteArray>()
                val offset = secondArg<Int>()
                val count = thirdArg<Int>()
                for (index in offset until offset + count) write(bytes[index].toInt() and 255)
            }
        }

        fun client(
            context: suspend () -> Result<ProviderContext, String> = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {
                Result.Success(ProviderContext())
            } },
            waitForIdle: suspend (Long) -> Unit = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers {
                awaitCancellation()
                Unit
            } },
        ) = ProviderTestClient(context,
            waitForIdle,
            deviceControl = deviceControl,
            ioDispatcher = ioDispatcher,
            host = mockk<AgentHostGateway> { coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                val owner = thirdArg<String>()
                connections.incrementAndGet()
            Result.Success(run {
                    val commandOutput = output
                    var resourceClosed = false
                    every { events(any()) } returns flow { eventCallback = { value -> events.trySend(value).isSuccess }; for (event in events) emit(appJson.parseToJsonElement(event).jsonObject) }
                    every { send(any(), any()) } answers {
                        val frame = secondArg<JsonObject>()
                        captureResult({ it.message ?: "Provider settings stopped." }) {
                            commandOutput.write((frame.toString() + "\n").toByteArray())
                            commandOutput.flush()
                        }
                    }
                    every { close(any()) } answers {
                        if (!resourceClosed) { resourceClosed = true;
                closures.incrementAndGet()
                events.close()
                deviceControl.unregister(owner)
                Unit
             }
                        Unit
                    }
                    coEvery { awaitClosed(any()) } returns Result.Success(Unit)
                    AgentWorkerId("provider")
                })
            } })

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
            put("data", appJson.encodeToJsonElement(catalog))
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
            put("data", appJson.encodeToJsonElement(catalog))
        })

        fun prompt(prompt: AuthPrompt) = event(buildJsonObject {
            put("type", "auth_prompt")
            put("prompt", appJson.encodeToJsonElement(prompt))
        })

        fun immediatePrompt(prompt: AuthPrompt) {
            val event = buildJsonObject {
                put("type", "auth_prompt")
                put("requestId", requireNotNull(loginId))
                put("prompt", appJson.encodeToJsonElement(prompt))
            }
            check(requireNotNull(eventCallback)(event.toString()))
        }

        fun lateAuthentication(requestId: String, prompt: AuthPrompt) {
            event(buildJsonObject {
                put("type", "auth_prompt")
                put("requestId", requestId)
                put("prompt", appJson.encodeToJsonElement(prompt))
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
            check(events.trySend(tagged.toString()).isSuccess)
        }

        override fun close() { events.close(); input.close(); commands.close() }
    }
}
