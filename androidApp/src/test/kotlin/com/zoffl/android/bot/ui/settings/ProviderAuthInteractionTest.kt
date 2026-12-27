package com.zoffl.android.bot.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.fixtures.fixtureProviderAuth
import com.zoffl.android.bot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthOption
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.settings.ActiveAuthPrompt
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthStage
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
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
        assertIs<ProviderAuthStage.Finished>(model.state.value.stage)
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
        val state = model.state.value
        assertIs<ProviderAuthStage.Finished>(state.stage)
        assertEquals("Friendly provider", state.providerName)
    }

    @Test
    fun aDoubleSubmissionCannotAnswerTheFollowingPrompt() = test { store ->
        val session = ProviderScenario()
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "provider", "oauth")
        store.put("auth", model)
        runCurrent()
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Secret, "First key")),
            sessionToken = session.activeSessionToken!!,
        )
        runCurrent()
        model.respond("first answer").assertSuccess()
        model.respond("first answer").assertSuccess()
        runCurrent()
        assertEquals(listOf("first answer"), session.responses)
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p2", AuthPrompt.Input(AuthInputKind.Text, "Next code")),
            sessionToken = session.activeSessionToken!!,
        )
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
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Text, "Type a response")),
            sessionToken = session.activeSessionToken!!,
        )
        runCurrent()
        model.choose("option")
        val prompt = AuthPrompt.Select("Choose a method", options = listOf(AuthOption("first", "First"), AuthOption("second", "Second")))
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p2", prompt, submitting = true),
            sessionToken = session.activeSessionToken!!,
        )
        runCurrent()
        model.respond("second")
        model.choose("second")
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p2", prompt),
            sessionToken = session.activeSessionToken!!,
        )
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
        val prompt = AuthPrompt.Input(AuthInputKind.Secret, "Enter the key")
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p1", prompt),
            sessionToken = session.activeSessionToken!!,
        )
        runCurrent()
        model.respond("first reply")
        runCurrent()
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p1", prompt, error = "Could not deliver the reply"),
            sessionToken = session.activeSessionToken!!,
        )
        runCurrent()
        val active = assertIs<ProviderAuthStage.Active>(model.state.value.stage)
        assertEquals(UiText.Literal("Could not deliver the reply"), active.prompt?.error)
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

        model.cancel()
        runCurrent()
        assertEquals(UiText.Literal("Discard failed"), assertIs<ProviderAuthStage.Failed>(model.state.value.stage).error)
        model.cancel()
        runCurrent()
        assertIs<ProviderAuthStage.Cancelled>(model.state.value.stage)
        coVerify(exactly = 2) { session.mock.discardProvider("draft") }
    }

    @Test
    fun removingAStoredProviderCancelsSignInAndFinishes() = test { store ->
        val catalog = ProviderCatalog(
            providers = listOf(ModelProvider("provider", "Provider", true, emptyList(), "stored", removable = true)),
        )
        val session = ProviderScenario().apply {
            loadAction = { Result.Success(catalog) }
        }
        coEvery { session.mock.removeProvider("provider") } returnsMany listOf(
            Result.Failure("Remove failed"),
            Result.Success(Unit),
        )
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "provider", "api_key")
        store.put("auth", model)
        runCurrent()
        assertTrue(model.state.value.canRemove)

        model.remove()
        runCurrent()
        assertEquals(UiText.Literal("Remove failed"), assertIs<ProviderAuthStage.Failed>(model.state.value.stage).error)

        model.remove()
        runCurrent()
        assertIs<ProviderAuthStage.Finished>(model.state.value.stage)
        coVerify(exactly = 2) { session.mock.removeProvider("provider") }
    }

    @Test
    fun blankSecretResponseIsRejected() = test { store ->
        val session = ProviderScenario()
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browser, interaction.clipboard, "provider", "api_key")
        store.put("auth", model)
        runCurrent()
        session.auth.value = ProviderAuthState.Active(
            activePrompt = ActiveAuthPrompt("p1", AuthPrompt.Input(AuthInputKind.Secret, "Enter API key")),
            sessionToken = session.activeSessionToken!!,
        )
        runCurrent()

        assertIs<Result.Failure<String>>(model.respond("   "))
        assertEquals(emptyList<String>(), session.responses)
        model.respond("secret-key").assertSuccess()
        assertEquals(listOf("secret-key"), session.responses)
    }
}
