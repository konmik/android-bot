package com.zoffl.mybot.ui.settings

import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery

import com.zoffl.mybot.fixtures.fixtureProviderAuth
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderAuthInteractionTest {
    private class InteractionScenario {
        val opened = mutableListOf<String>()
        val copied = mutableListOf<String>()
        var copyAction: suspend () -> Unit = {}
        val mock = mockk<AndroidProviderInteraction> {
            every { openBrowser(any()) } answers {
                opened.add(firstArg())
                Result.Success(Unit)
            }
            coEvery { copy(any()) } coAnswers {
                copied.add(firstArg())
                copyAction()
                Result.Success(Unit)
            }
        }
    }

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try { action(store) } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test
    fun aCompletedRestoredEntryDoesNotRestartSignInOrShowAnInterruption() = test { store ->
        val saved = SavedStateHandle(mapOf("started" to true, "finished" to true))
        var loads = 0
        val session = ProviderScenario().apply {
            loadAction = { loads++; Result.Success(ProviderCatalog()) }
        }
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "oauth", savedState = saved)
        store.put("auth", model)
        model.signIn()
        runCurrent()
        assertEquals(0, loads)
        assertTrue(model.state.value.finished)
        assertNull(model.state.value.error)
    }

    @Test
    fun signInUsesTheConfiguredProviderNameAndStartsOnceInTheProvidedScope() = test { store ->
        val available = AvailableModel("provider", "model", "Model")
        val catalog = ProviderCatalog(
            providers = listOf(
                ModelProvider("another", "Another", false, emptyList(), null),
                ModelProvider("provider", "Friendly provider", true, emptyList(), null),
            ),
            models = listOf(available),
            defaultModel = available.ref,
        )
        val calls = mutableListOf<Pair<String, String>>()
        val session = ProviderScenario().apply {
            loadAction = { Result.Success(catalog) }
            loginAction = { provider, method ->
                calls.add(provider to method)
                Result.Success(catalog)
            }
        }
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "oauth")
        store.put("auth", model)
        model.signIn()
        model.signIn()
        runCurrent()
        assertEquals(listOf("provider" to "oauth"), calls)
        assertEquals("Friendly provider", model.state.value.providerName)
        assertTrue(model.state.value.finished)
        assertNull(model.state.value.error)
    }

    @Test
    fun browserRequestsDependOnBothTheLinkAndItsEventType() = test { store ->
        val interaction = InteractionScenario()
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.mock, "provider", "oauth")
        store.put("auth", model)
        model.signIn()
        runCurrent()
        session.auth.value = ProviderAuthState(running = true, eventType = "auth_url", message = "Preparing a link")
        runCurrent()
        assertTrue(interaction.opened.isEmpty())
        val device = ProviderAuthState(running = true, url = "https://example.test/device", eventType = "device_code", userCode = "ABCD")
        session.auth.value = device
        runCurrent()
        assertTrue(interaction.opened.isEmpty())
        val browser = device.copy(eventType = "auth_url")
        session.auth.value = browser
        runCurrent()
        session.auth.value = browser.copy(message = "Waiting for the browser")
        runCurrent()
        assertEquals(listOf("https://example.test/device"), interaction.opened)
        session.auth.value = device
        runCurrent()
        session.auth.value = browser
        runCurrent()
        assertEquals(listOf("https://example.test/device", "https://example.test/device"), interaction.opened)
    }

    @Test
    fun aDoubleSubmissionCannotAnswerTheFollowingPrompt() = test { store ->
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "oauth")
        store.put("auth", model)
        model.signIn()
        runCurrent()
        session.auth.value = ProviderAuthState(running = true, prompt = AuthPrompt("first", "secret", "First key"))
        runCurrent()
        model.editResponse("first answer")
        model.respond()
        model.respond()
        runCurrent()
        assertEquals(listOf("first" to "first answer"), session.responses)
        session.auth.value = ProviderAuthState(running = true, prompt = AuthPrompt("second", "input", "Next code"))
        runCurrent()
        assertEquals(listOf("first" to "first answer"), session.responses)
        assertEquals("", model.state.value.response)
        model.editResponse("second answer")
        model.respond()
        runCurrent()
        assertEquals(listOf("first" to "first answer", "second" to "second answer"), session.responses)
    }

    @Test
    fun onlyAnAvailableChoiceOnTheCurrentUnsubmittedPromptCanBeSelected() = test { store ->
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "oauth")
        store.put("auth", model)
        model.respond()
        model.choose("absent", "option")
        model.signIn()
        runCurrent()
        session.auth.value = ProviderAuthState(running = true, prompt = AuthPrompt("text", "input", "Type a response"))
        runCurrent()
        model.choose("text", "option")
        val prompt = AuthPrompt("selection", "select", "Choose a method", options = listOf(AuthOption("first", "First"), AuthOption("second", "Second")))
        session.auth.value = ProviderAuthState(running = true, prompt = prompt, submission = "being-sent")
        runCurrent()
        model.respond()
        model.choose("selection", "second")
        session.auth.value = ProviderAuthState(running = true, prompt = prompt)
        runCurrent()
        model.choose("text", "second")
        model.choose("selection", "missing")
        runCurrent()
        assertTrue(session.responses.isEmpty())
        model.choose("selection", "second")
        runCurrent()
        assertEquals(listOf("selection" to "second"), session.responses)
    }

    @Test
    fun aReplyCanBeEditedAndRetriedAfterItsDeliveryFails() = test { store ->
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "oauth")
        store.put("auth", model)
        model.signIn()
        runCurrent()
        val prompt = AuthPrompt("key", "secret", "Enter the key")
        session.auth.value = ProviderAuthState(running = true, prompt = prompt)
        runCurrent()
        model.editResponse("first reply")
        model.respond()
        runCurrent()
        session.auth.value = ProviderAuthState(running = true, prompt = prompt, error = "Could not deliver the reply")
        runCurrent()
        assertEquals("Could not deliver the reply", model.state.value.error)
        assertEquals("first reply", model.state.value.response)
        assertFalse(model.state.value.finished)
        model.editResponse("retry reply")
        model.respond()
        runCurrent()
        assertEquals(listOf("key" to "first reply", "key" to "retry reply"), session.responses)
    }

    @Test
    fun aNewCodeClearsCopyConfirmationAndRejectsAnOlderCopyCompletion() = test { store ->
        val interaction = InteractionScenario()
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.mock, "provider", "oauth")
        store.put("auth", model)
        model.signIn()
        runCurrent()
        val device = ProviderAuthState(running = true, eventType = "device_code", url = "https://example.test/device", userCode = "FIRST")
        session.auth.value = device
        runCurrent()
        model.copyCode("FIRST")
        runCurrent()
        assertEquals("Code copied to clipboard", model.state.value.copyStatus)
        session.auth.value = device.copy(message = "Waiting for confirmation")
        runCurrent()
        assertEquals("Code copied to clipboard", model.state.value.copyStatus)
        val copied = CompletableDeferred<Unit>()
        interaction.copyAction = { copied.await() }
        model.copyCode("FIRST")
        runCurrent()
        session.auth.value = device.copy(userCode = "SECOND")
        runCurrent()
        copied.complete(Unit)
        runCurrent()
        assertNull(model.state.value.copyStatus)
        model.copyCode("SECOND")
        runCurrent()
        assertEquals(listOf("FIRST", "FIRST", "SECOND"), interaction.copied)
        assertEquals("Code copied to clipboard", model.state.value.copyStatus)
    }

    @Test
    fun clearingTheEntryDoesNotConfirmAnInFlightNativeCopy() = test { store ->
        val interaction = InteractionScenario()
        val completed = CompletableDeferred<Unit>()
        var nativeCopyFinished = false
        interaction.copyAction = {
            withContext(NonCancellable) { completed.await() }
            nativeCopyFinished = true
        }
        val scenario = ProviderScenario()
        val model = fixtureProviderAuth(scenario.mock, scenario.authentication, interaction.mock, "provider", "oauth")
        store.put("auth", model)
        model.copyCode("ABCD")
        runCurrent()
        store.clear()
        completed.complete(Unit)
        runCurrent()
        assertTrue(nativeCopyFinished)
        assertEquals(listOf("ABCD"), interaction.copied)
        assertNull(model.state.value.copyStatus)
        assertFalse(model.state.value.finished)
    }
}
