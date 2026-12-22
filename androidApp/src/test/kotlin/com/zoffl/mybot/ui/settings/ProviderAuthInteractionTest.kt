package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureProviderAuth
import com.zoffl.mybot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.mybot.gateway.settings.AndroidClipboard
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthUiState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderAuthInteractionTest {
    private class InteractionScenario {
        val opened = mutableListOf<String>()
        val copied = mutableListOf<String>()
        val browser = mockk<AndroidBrowserLauncher> {
            coEvery { openBrowser(any()) } coAnswers {
                opened.add(firstArg())
                Result.Success(Unit)
            }
        }
        val clipboard = mockk<AndroidClipboard> {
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
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "provider", "oauth", savedState = saved)
        store.put("auth", model)
        runCurrent()
        assertEquals(0, loads)
        assertIs<ProviderAuthUiState.Finished>(model.state.value)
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
            defaultModel = modelRefOf(available),
        )
        val calls = mutableListOf<Pair<String, String>>()
        val session = ProviderScenario().apply {
            loadAction = { Result.Success(catalog) }
            loginAction = { provider, method ->
                calls.add(provider to method)
                Result.Success(catalog)
            }
        }
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "provider", "oauth")
        store.put("auth", model)
        runCurrent()
        assertEquals(listOf("provider" to "oauth"), calls)
        val finished = assertIs<ProviderAuthUiState.Finished>(model.state.value)
        assertEquals("Friendly provider", finished.providerName)
    }

    @Test
    fun aDoubleSubmissionCannotAnswerTheFollowingPrompt() = test { store ->
        val session = ProviderScenario()
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "provider", "oauth")
        store.put("auth", model)
        runCurrent()
        session.auth.value = ProviderAuthState.Active(prompt = AuthPrompt("secret", "First key"))
        runCurrent()
        model.respond("first answer").assertSuccess()
        model.respond("first answer").assertSuccess()
        runCurrent()
        assertEquals(listOf("first answer"), session.responses)
        session.auth.value = ProviderAuthState.Active(prompt = AuthPrompt("input", "Next code"))
        runCurrent()
        model.respond("second answer").assertSuccess()
        runCurrent()
        assertEquals(listOf("first answer", "second answer"), session.responses)
    }

    @Test
    fun onlyAnAvailableChoiceOnTheCurrentUnsubmittedPromptCanBeSelected() = test { store ->
        val session = ProviderScenario()
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "provider", "oauth")
        store.put("auth", model)
        model.respond("answer")
        model.choose("option")
        runCurrent()
        session.auth.value = ProviderAuthState.Active(prompt = AuthPrompt("input", "Type a response"))
        runCurrent()
        model.choose("option")
        val prompt = AuthPrompt("select", "Choose a method", options = listOf(AuthOption("first", "First"), AuthOption("second", "Second")))
        session.auth.value = ProviderAuthState.Active(prompt = prompt, submitting = true)
        runCurrent()
        model.respond("second")
        model.choose("second")
        session.auth.value = ProviderAuthState.Active(prompt = prompt)
        runCurrent()
        model.choose("missing")
        runCurrent()
        assertTrue(session.responses.isEmpty())
        model.choose("second")
        runCurrent()
        assertEquals(listOf("second"), session.responses)
    }

    @Test
    fun aReplyCanBeRetriedAfterItsDeliveryFails() = test { store ->
        val session = ProviderScenario()
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "provider", "oauth")
        store.put("auth", model)
        runCurrent()
        val prompt = AuthPrompt("secret", "Enter the key")
        session.auth.value = ProviderAuthState.Active(prompt = prompt)
        runCurrent()
        model.respond("first reply")
        runCurrent()
        session.auth.value = ProviderAuthState.Active(prompt = prompt, error = "Could not deliver the reply")
        runCurrent()
        val active = assertIs<ProviderAuthUiState.Active>(model.state.value)
        assertEquals(UiText.Literal("Could not deliver the reply"), active.error)
        model.respond("retry reply")
        runCurrent()
        assertEquals(listOf("first reply", "retry reply"), session.responses)
    }

    @Test
    fun cancellingADraftDiscardsItAndReportsDiscardFailures() = test { store ->
        val session = ProviderScenario()
        coEvery { session.mock.discardProvider("draft") } returnsMany listOf(
            Result.Failure("Discard failed"),
            Result.Success(Unit),
        )
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(
            session.mock,
            session.authentication,
            interaction.browser,
            interaction.clipboard,
            "provider",
            "oauth",
            savedState = SavedStateHandle(mapOf("draft-id" to "draft")),
        )
        store.put("auth", model)
        runCurrent()

        assertEquals("Discard failed", model.cancel().assertFailure())
        model.cancel().assertSuccess()
        coVerify(exactly = 2) { session.mock.discardProvider("draft") }
    }
}
