package com.zoffl.android.bot.settings
import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthOption
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProviderModelsClientConcurrencyTest {
    @Test
    fun queuedRequestsStayWorkingAndClosingDuringConnectionAcquisitionClosesItsLateWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val first = async(Dispatchers.IO) { client.load() }
                withTimeout(5_000) { entered.await() }
                val queued = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.load() } }
                assertEquals(Readiness.Loading, client.state.value)
                queued.cancelAndJoin()
                assertEquals(Readiness.Loading, client.state.value)
                val closing = async(Dispatchers.IO) { client.close() }
                withTimeout(5_000) { client.state.first { it == Readiness.NotSetUp } }
                assertEquals(Readiness.NotSetUp, client.state.value)
                release.complete(Unit)
                withTimeout(5_000) { closing.await() }
                withTimeout(5_000) { first.await() }.assertFailure()
                withTimeout(5_000) { transport.closed.await() }
                assertTrue(transport.commands.isEmpty())
            } finally {
                release.complete(Unit)
                client.close()
            }
        }
    }

    @Test
    fun leavingSettingsCancelsAuthenticationAndIgnoresLatePrompts() = runBlocking {
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                }
            })
            try {
                val login = async(Dispatchers.IO) { runCatching { client.signIn("native", "oauth") } }
                assertEquals("login", transport.command()["type"]?.jsonPrimitive?.content)
                login.cancelAndJoin()
                withTimeout(5_000) { login.join() }
                assertTrue(login.isCancelled)
                transport.prompt("late", AuthPrompt.Input(AuthInputKind.Secret, "Late prompt"))
                val catalog = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")))
                transport.event(buildJsonObject { put("type", "catalog"); put("data", catalogJson(catalog)) })
                withTimeout(5_000) { client.state.first { hasCatalog(it, catalog) } }
                assertFalse(client.authentication.state.value is ProviderAuthState.Active)
                assertFalse(transport.closed.isCompleted)
            } finally { client.close() }
        }
    }

    @Test
    fun aCompletedCatalogCannotBeReplacedByAnOlderRefreshResponse() = runBlocking {
        val continuations = LinkedBlockingQueue<Runnable>()
        val dispatcher = spyk(Dispatchers.Unconfined).apply {
            every { isDispatchNeeded(any()) } returns true
            every { dispatch(any(), any()) } answers { continuations.add(secondArg()); Unit }
        }
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                }
            })
            val request = async(dispatcher, start = CoroutineStart.UNDISPATCHED) { client.refresh().assertSuccess() }
            try {
                val refreshing = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")), refreshing = true)
                val completed = refreshing.copy(refreshing = false)
                transport.respond(transport.command(), refreshing)
                transport.event(buildJsonObject {
                    put("type", "catalog")
                    put("data", catalogJson(completed))
                })
                withTimeout(5_000) { client.state.first { hasCatalog(it, completed) } }
                assertFalse(request.isCompleted)
                while (!request.isCompleted) checkNotNull(continuations.poll(5, TimeUnit.SECONDS)).run()
                assertEquals(Unit, withTimeout(5_000) { request.await() })
                assertEquals(completed, assertPartialCatalog(client))
            } finally {
                request.cancel()
                while (true) (continuations.poll() ?: break).run()
                client.close()
            }
        }
    }

    @Test
    fun closingSettingsWhileConnectingClosesTheLateWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val result = async(Dispatchers.IO) { client.load() }
                withTimeout(5_000) { entered.await() }
                val closing = async(Dispatchers.IO) { client.close() }
                withTimeout(5_000) { client.state.first { it == Readiness.NotSetUp } }
                release.complete(Unit)
                withTimeout(5_000) { closing.await() }
                withTimeout(5_000) { result.await() }.assertFailure()
                withTimeout(5_000) { transport.closed.await() }
                assertEquals(Readiness.NotSetUp, client.state.value)
                assertTrue(transport.commands.isEmpty())
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingTheOpeningRequestDoesNotRetainItsWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val request = async(Dispatchers.IO) { client.query(ProviderQuery()).assertSuccess() }
                withTimeout(5_000) { entered.await() }
                request.cancel()
                release.complete(Unit)
                withTimeout(5_000) { request.cancelAndJoin(); transport.closed.await() }
                assertEquals(Readiness.Loading, client.state.value)
                assertTrue(transport.commands.isEmpty())
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingAQueuedLoginDoesNotStartItOrCancelTheNextAttempt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val load = async(Dispatchers.IO) { client.load().assertSuccess() }
                withTimeout(5_000) { entered.await() }
                val cancelled = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.signIn("native", "oauth") } }
                cancelled.cancelAndJoin()
                release.complete(Unit)
                val first = transport.command()
                assertEquals("get_catalog", first.getValue("type").jsonPrimitive.content)
                transport.respond(first, ProviderCatalog())
                withTimeout(5_000) { load.await() }
                withTimeout(5_000) { cancelled.join() }
                assertTrue(cancelled.isCancelled)
                assertTrue(transport.commands.isEmpty())
                val next = async(Dispatchers.IO) { client.signIn("native", "oauth").assertSuccess() }
                val command = transport.command()
                assertEquals("login", command.getValue("type").jsonPrimitive.content)
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { next.await() }
                assertFalse(client.authentication.state.value is ProviderAuthState.Active)
            } finally { client.close() }
        }
    }

    @Test
    fun consecutiveNativeAuthenticationPromptsKeepTheirOwnIds(): Unit = runBlocking {
        val prompts = listOf(
            "choice" to AuthPrompt.Select("Choose a method", options = listOf(AuthOption("browser", "Browser"))),
            "profile" to AuthPrompt.Input(AuthInputKind.Text, "Enter a profile"),
            "credential" to AuthPrompt.Input(AuthInputKind.Secret, "Enter a credential"),
            "callback" to AuthPrompt.Input(AuthInputKind.ManualCode, "Enter the callback"),
        )
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                }
            })
            transport.onCommand = { command ->
                if (command.getValue("type").jsonPrimitive.content == "auth_response") {
                    val index = prompts.indexOfFirst { it.first == command.getValue("promptId").jsonPrimitive.content }
                    val (nextId, nextPrompt) = prompts[index + 1]
                    transport.prompt(nextId, nextPrompt)
                }
            }
            try {
                val login = async(Dispatchers.IO) { client.signIn("native", "oauth").assertSuccess() }
                val command = transport.command()
                transport.prompt(prompts.first().first, prompts.first().second)
                withTimeout(5_000) { client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == prompts.first().second } }
                for (index in 0 until prompts.lastIndex) {
                    val (previousId, _) = prompts[index]
                    val (_, next) = prompts[index + 1]
                    if (index == 0) client.authentication.choose("browser").assertSuccess() else client.respond("native-answer-$index").assertSuccess()
                    val answer = transport.command()
                    assertEquals("auth_response", answer.getValue("type").jsonPrimitive.content)
                    assertEquals(previousId, answer.getValue("promptId").jsonPrimitive.content)
                    withTimeout(5_000) { client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == next } }
                    transport.event(buildJsonObject { put("type", "auth_prompt_closed"); put("promptId", previousId) })
                    transport.event(buildJsonObject {
                        put("type", "auth_event")
                        put("event", buildJsonObject { put("type", "progress"); put("message", "Native step $index") })
                    })
                    val state = withTimeout(5_000) { client.authentication.state.first { (it as? ProviderAuthState.Active)?.message == UiText.Literal("Native step $index") } } as ProviderAuthState.Active
                    assertEquals(next, state.activePrompt?.prompt)
                    assertTrue(transport.commands.isEmpty())
                }
                transport.event(buildJsonObject { put("type", "auth_prompt_closed"); put("promptId", prompts.last().first) })
                transport.event(buildJsonObject {
                    put("type", "auth_event")
                    put("event", buildJsonObject { put("type", "progress"); put("message", "Native callback completed") })
                })
                withTimeout(5_000) { client.authentication.state.first { (it as? ProviderAuthState.Active)?.message == UiText.Literal("Native callback completed") } }
                assertNull((client.authentication.state.value as ProviderAuthState.Active).activePrompt)
                client.respond("late-callback").assertFailure()
                assertTrue(transport.commands.isEmpty())
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { login.await() }
                assertFalse(client.authentication.state.value is ProviderAuthState.Active)
            } finally { client.close() }
        }
    }

    @Test
    fun aStoppedWorkerEndsRefreshAndKeepsTheReceivedCatalog() = runBlocking {
        for (fatal in listOf(false, true)) ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                }
            })
            try {
                val expected = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")), refreshing = true)
                val request = async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), expected)
                assertEquals(Unit, withTimeout(5_000) { request.await() })
                if (fatal) transport.event(buildJsonObject { put("type", "fatal"); put("error", "Native worker disconnected.") })
                else transport.end()
                val stoppedState = withTimeout(5_000) {
                    client.state.first { current ->
                        when (current) {
                            is Readiness.Ready -> current.state.catalog.refreshError != null
                            is Readiness.Partial -> (current.state as? ProviderSetupState.NeedsDefault)?.catalog?.refreshError != null
                            Readiness.Loading, Readiness.NotSetUp -> false
                        }
                    }
                }
                val stopped = when (stoppedState) {
                    is Readiness.Partial -> (stoppedState.state as? ProviderSetupState.NeedsDefault)?.catalog
                    is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> throw AssertionError("Expected incomplete provider settings, got $stoppedState")
                }
                assertEquals(if (fatal) "Native worker disconnected." else "Provider settings stopped.", stopped?.refreshError)
                assertEquals(expected.models, assertPartialCatalog(client).models)
                assertFalse(assertPartialCatalog(client).refreshing)
            } finally { client.close() }
        }
    }

    @Test
    fun connectionAndCommandUseTheSameCapturedProject(): Unit = runBlocking {
        val original = ProviderContext("/projects/actual", ModelRef("native", "model"))
        var context = original
        val entered = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(context) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); val cwd = secondArg<String>();
                entered.complete(cwd)
                release.await()
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val request = async(Dispatchers.IO) { client.load().assertSuccess() }
                assertEquals(original.cwd, withTimeout(5_000) { entered.await() })
                context = ProviderContext()
                release.complete(Unit)
                val command = transport.command()
                assertEquals(contextJson(original), command.getValue("context"))
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { request.await() }
            } finally { client.close() }
        }
    }

    @Test
    fun providerRequestsWaitForProjectContextAndUseItsProject() = runBlocking<Unit> {
        val context = CompletableDeferred<ProviderContext>()
        val actual = ProviderContext("/projects/real-project")
        ProviderHostTransport().use { transport ->
            val opened = CompletableDeferred<String>()
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(context.await()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); val cwd = secondArg<String>();
                opened.complete(cwd)
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val request = async(start = CoroutineStart.UNDISPATCHED) { client.load().assertSuccess() }
                assertFalse(opened.isCompleted)
                context.complete(actual)
                val command = transport.command()
                assertEquals(actual.cwd, withTimeout(5_000) { opened.await() })
                assertEquals(contextJson(actual), command.getValue("context"))
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { request.await() }
                val query = async(Dispatchers.IO) { client.query(ProviderQuery()).assertSuccess() }
                val next = transport.command()
                assertEquals(contextJson(actual), next.getValue("context"))
                transport.respond(next, ProviderCatalog())
                withTimeout(5_000) { query.await() }
            } finally { client.close() }
        }
    }
}
