package com.zoffl.android.bot.settings

import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.working
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderAuthenticationPromptTest {
    private val first = AvailableModel("test", "first", "First")
    private val configured = ProviderCatalog(models = listOf(first), defaultModel = modelRefOf(first))

    @Test
    fun aPromptReplacedWhileAnAnswerReturnsCannotReceiveTheObsoleteAnswer() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val previous = AuthPrompt.Input(AuthInputKind.Secret, "Previous key")
                val replacement = AuthPrompt.Input(AuthInputKind.Secret, "Replacement key")
                val running = backgroundScope.async { client.signIn("test", "api_key").assertSuccess() }
                val command = transport.command()
                transport.prompt("previous", previous)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == previous }
                transport.prompt("replacement", replacement)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == replacement }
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
    fun cancellingBeforeSignInDoesNotOpenAConnection() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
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
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val firstRun = backgroundScope.async { client.signIn("first", "api_key") }
                val firstCommand = transport.command()
                assertEquals("login", firstCommand["type"]?.jsonPrimitive?.content)
                val firstPrompt = AuthPrompt.Input(AuthInputKind.Secret, "First key")
                transport.prompt("first-prompt", firstPrompt)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == firstPrompt }
                firstRun.cancelAndJoin()
                firstRun.join()
                assertTrue(firstRun.isCancelled)
                val cancellation = transport.command("cancel_auth")
                assertEquals(firstCommand.getValue("id").jsonPrimitive.content, cancellation.getValue("requestId").jsonPrimitive.content)
                val secondRun = backgroundScope.async { client.signIn("second", "api_key").assertSuccess() }
                val secondCommand = transport.command("login")
                val secondPrompt = AuthPrompt.Input(AuthInputKind.Secret, "Second key")
                transport.prompt("second-prompt", secondPrompt)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == secondPrompt }
                transport.lateAuthentication(firstCommand.getValue("id").jsonPrimitive.content, "first-prompt", firstPrompt)
                transport.progress(secondCommand.getValue("id").jsonPrimitive.content, "Current login")
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.message == UiText.Literal("Current login") }
                val active = client.authentication.state.value as ProviderAuthState.Active
                assertEquals(secondPrompt, active.activePrompt?.prompt)
                assertNull(active.url)
                client.respond("answer").assertSuccess()
                val response = transport.command()
                assertEquals("auth_response", response.getValue("type").jsonPrimitive.content)
                assertEquals("second-prompt", response.getValue("promptId").jsonPrimitive.content)
                assertEquals("answer", response.getValue("value").jsonPrimitive.content)
                transport.respond(secondCommand, configured)
                assertEquals(Unit, secondRun.await())
                runCurrent()
                assertEquals(configured, assertProviderPartialCatalog(client))
                assertEquals(ProviderAuthState.Idle, client.authentication.state.value)
                secondRun.cancelAndJoin()
            } finally { client.close() }
        }
    }

    @Test
    fun aFailedPromptSubmissionCanRetryWithoutReplacingANewerPrompt() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val running = backgroundScope.async { client.signIn("test", "api_key").assertSuccess() }
                val command = transport.command()
                val firstPrompt = AuthPrompt.Input(AuthInputKind.Secret, "First")
                transport.prompt("first", firstPrompt)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == firstPrompt }
                transport.onAuthResponse = {
                    transport.onAuthResponse = null
                    Result.Failure("response failed")
                }
                client.respond("first").assertFailure()
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.error == "response failed" }
                assertEquals(firstPrompt, (client.authentication.state.value as ProviderAuthState.Active).activePrompt?.prompt)
                assertEquals("first", transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                val nextPrompt = AuthPrompt.Input(AuthInputKind.Secret, "Next")
                transport.onAuthResponse = {
                    transport.onAuthResponse = null
                    client.respond("duplicate").assertSuccess()
                    transport.prompt("next", nextPrompt)
                    runCurrent()
                    Result.Failure("another failure")
                }
                client.respond("retry").assertFailure()
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == nextPrompt }
                runCurrent()
                val active = client.authentication.state.value as ProviderAuthState.Active
                assertEquals(nextPrompt, active.activePrompt?.prompt)
                assertNull(active.activePrompt?.error)
                assertFalse(active.activePrompt?.submitting == true)
                assertEquals("first", transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                assertTrue(transport.commands.tryReceive().isFailure)
                client.respond("answer").assertSuccess()
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt == null }
                assertNull((client.authentication.state.value as ProviderAuthState.Active).activePrompt)
                assertEquals("next", transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                transport.respond(command, configured)
                running.await()
            } finally { client.close() }
        }
    }

    @Test
    fun aRejectedConcurrentLoginCannotCancelTheActiveLogin() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.signIn("first", "api_key").assertSuccess() }
                val command = transport.command()
                client.signIn("second", "api_key").assertFailure()
                val prompt = AuthPrompt.Input(AuthInputKind.Secret, "Key")
                transport.prompt("active-prompt", prompt)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == prompt }
                assertTrue(client.authentication.state.value is ProviderAuthState.Active)
                assertTrue(transport.commands.tryReceive().isFailure)
                transport.respond(command, configured)
                assertEquals(Unit, pending.await())
                runCurrent()
                assertEquals(configured, assertProviderPartialCatalog(client))
                pending.cancelAndJoin()
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingALoginWaitingBehindAnotherRequestSendsNoLoginCommand() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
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
                assertEquals(configured, assertProviderPartialCatalog(client))
                assertFalse(assertProviderPartial(client).working)
            } finally { client.close() }
        }
    }

    @Test
    fun aSuccessfulPromptSubmissionCannotClearANewerNativePrompt() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val running = backgroundScope.async { client.signIn("test", "api_key").assertSuccess() }
                val command = transport.command()
                val firstPrompt = AuthPrompt.Input(AuthInputKind.Secret, "First")
                transport.prompt("first", firstPrompt)
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == firstPrompt }
                val nextPrompt = AuthPrompt.Input(AuthInputKind.Secret, "Next")
                transport.onAuthResponse = {
                    transport.onAuthResponse = null
                    transport.prompt("next", nextPrompt)
                    Result.Success(Unit)
                }
                client.respond("first answer").assertSuccess()
                client.authentication.state.first { (it as? ProviderAuthState.Active)?.activePrompt?.prompt == nextPrompt }
                runCurrent()
                val active = client.authentication.state.value as ProviderAuthState.Active
                assertEquals(nextPrompt, active.activePrompt?.prompt)
                assertFalse(active.activePrompt?.submitting == true)
                assertEquals("first", transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                client.respond("next answer").assertSuccess()
                assertEquals("next", transport.command("auth_response").getValue("promptId").jsonPrimitive.content)
                transport.respond(command, configured)
                running.await()
            } finally { client.close() }
        }
    }
}
