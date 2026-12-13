package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureProviderAuth
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ref
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
        val mock = mockk<AndroidProviderInteraction> {
            every { openBrowser(any()) } answers {
                opened.add(firstArg())
                Result.Success(Unit)
            }
            coEvery { copy(any()) } coAnswers {
                copied.add(firstArg())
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
    fun aDoubleSubmissionCannotAnswerTheFollowingPrompt() = test { store ->
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "oauth")
        store.put("auth", model)
        model.signIn()
        runCurrent()
        session.auth.value = ProviderAuthState(running = true, prompt = AuthPrompt("first", "secret", "First key"))
        runCurrent()
        model.respond("first", "first answer").assertSuccess()
        model.respond("first", "first answer").assertSuccess()
        runCurrent()
        assertEquals(listOf("first" to "first answer"), session.responses)
        session.auth.value = ProviderAuthState(running = true, prompt = AuthPrompt("second", "input", "Next code"))
        runCurrent()
        model.respond("first", "stale answer").assertSuccess()
        assertEquals(listOf("first" to "first answer"), session.responses)
        model.respond("second", "second answer").assertSuccess()
        runCurrent()
        assertEquals(listOf("first" to "first answer", "second" to "second answer"), session.responses)
    }

    @Test
    fun onlyAnAvailableChoiceOnTheCurrentUnsubmittedPromptCanBeSelected() = test { store ->
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "oauth")
        store.put("auth", model)
        model.respond("absent", "answer")
        model.choose("absent", "option")
        model.signIn()
        runCurrent()
        session.auth.value = ProviderAuthState(running = true, prompt = AuthPrompt("text", "input", "Type a response"))
        runCurrent()
        model.choose("text", "option")
        val prompt = AuthPrompt("selection", "select", "Choose a method", options = listOf(AuthOption("first", "First"), AuthOption("second", "Second")))
        session.auth.value = ProviderAuthState(running = true, prompt = prompt, submission = "being-sent")
        runCurrent()
        model.respond("selection", "second")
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
    fun aReplyCanBeRetriedAfterItsDeliveryFails() = test { store ->
        val session = ProviderScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "oauth")
        store.put("auth", model)
        model.signIn()
        runCurrent()
        val prompt = AuthPrompt("key", "secret", "Enter the key")
        session.auth.value = ProviderAuthState(running = true, prompt = prompt)
        runCurrent()
        model.respond("key", "first reply")
        runCurrent()
        session.auth.value = ProviderAuthState(running = true, prompt = prompt, error = "Could not deliver the reply")
        runCurrent()
        assertEquals("Could not deliver the reply", model.state.value.error)
        assertFalse(model.state.value.finished)
        model.respond("key", "retry reply")
        runCurrent()
        assertEquals(listOf("key" to "first reply", "key" to "retry reply"), session.responses)
    }

    @Test
    fun cancellingADraftDiscardsItAndReportsDiscardFailures() = test { store ->
        val session = ProviderScenario()
        coEvery { session.mock.discardProvider("draft") } returnsMany listOf(
            Result.Failure("Discard failed"),
            Result.Success(Unit),
        )
        val model = fixtureProviderAuth(
            session.mock,
            session.authentication,
            InteractionScenario().mock,
            "provider",
            "oauth",
            savedState = SavedStateHandle(mapOf("draft-id" to "draft")),
        )
        store.put("auth", model)
        model.signIn()
        runCurrent()

        assertEquals("Discard failed", model.cancel().assertFailure())
        model.cancel().assertSuccess()
        coVerify(exactly = 2) { session.mock.discardProvider("draft") }
    }
}
