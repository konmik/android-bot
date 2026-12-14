package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.settings.providereditor.ProviderEditorPhase
import com.zoffl.mybot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.mybot.ui.settings.providereditor.ProviderKeyInput
import com.zoffl.mybot.ui.settings.providereditor.canChooseMethod
import com.zoffl.mybot.ui.settings.providereditor.canConnect
import com.zoffl.mybot.ui.settings.providereditor.canSave
import com.zoffl.mybot.ui.settings.providereditor.handlesBack
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderKeyEntryTest {
    @Test
    fun anUnavailableProviderDoesNotStartAuthentication() = test { store ->
        val scenario = ProviderScenario()
        scenario.state.value = Readiness.Loading
        val model = editor(scenario, store)
        model.connect { _, _ -> error("Authentication must wait until the provider loads") }
        model.selectMethod("oauth")
        model.chooseKeyAnswer("old", "option")
        model.editKeyAnswer("old", "answer")
        model.submitKeyAnswer("old")
        runCurrent()
        assertNotNull(model.state.value.error)
        assertNull(model.state.value.method)
        assertFalse(model.state.value.canSave)
        model.connect { _, _ -> error("Authentication requires an available provider") }
        coVerify(exactly = 0) { assertNotNull(scenario.authentication.signIn(any(), any(), any())) }
    }

    @Test
    fun keyPreviewFailureAppearsOnlyForTheKeyMethod() = test { store ->
        val scenario = scenario()
        coEvery { scenario.authentication.signIn("added", "api_key", any()) } throws IllegalStateException()
        val model = editor(scenario, store, method = "oauth")
        runCurrent()
        assertNull(model.state.value.error)
        model.selectMethod("missing")
        model.selectMethod("oauth")
        assertEquals("oauth", model.state.value.method?.id)
        model.selectMethod("api_key")
        runCurrent()
        assertNotNull(model.state.value.error)
        assertEquals(ProviderKeyInput.Idle, model.state.value.keyInput)
        model.selectMethod("oauth")
        runCurrent()
        assertNull(model.state.value.error)
        coVerify(exactly = 1) { assertNotNull(scenario.mock.discardProvider(match { it != "draft" })) }
    }

    @Test
    fun stagedAnswerIsReusedOnlyForTheSamePromptAndASecondChallengeUsesItsOwnAnswer() = test { store ->
        val scenario = scenario()
        val preview = AuthPrompt("preview", "secret", "Access token")
        val next = AuthPrompt("challenge", "select", "Choose an account", options = listOf(AuthOption("account", "Account")))
        val secondSecret = AuthPrompt("confirm", "secret", "Confirm the token")
        val answer = "token"
        val received = mutableListOf<String>()
        val answers = Channel<Pair<String, String>>(Channel.UNLIMITED)
        every { scenario.authentication.respond(any(), any()) } answers {
            val promptId = firstArg<String>()
            val value = secondArg<String>()
            if (scenario.auth.value.prompt?.id == promptId) {
                scenario.auth.value = scenario.auth.value.copy(prompt = null)
                answers.trySend(promptId to value)
            }
            Result.Success(Unit)
        }
        suspend fun ask(prompt: AuthPrompt): String {
            scenario.auth.value = ProviderAuthState(running = true, prompt = prompt)
            while (true) {
                val (id, value) = answers.receive()
                if (id == prompt.id) return value
            }
        }
        preview(scenario, preview)
        coEvery { scenario.authentication.signIn("added", "api_key", "draft") } coAnswers {
            try {
                received += ask(preview.copy(id = "fresh-token"))
                received += ask(next)
                received += ask(secondSecret)
                scenario.state.value = providerFixtureState(catalog().copy(connectedDraftId = "draft"))
                Result.Success(Unit)
            } finally {
                scenario.auth.value = ProviderAuthState()
            }
        }
        val model = editor(scenario, store)
        runCurrent()
        val prepared = model.state.value.keyInput as ProviderKeyInput.Prompt
        assertFalse(model.state.value.canConnect)
        model.editKeyAnswer("obsolete", answer)
        model.submitKeyAnswer(prepared.request.id)
        runCurrent()
        assertTrue(received.isEmpty())
        model.editKeyAnswer(prepared.request.id, answer)
        model.submitKeyAnswer(prepared.request.id)
        runCurrent()
        assertEquals(listOf(answer), received)

        model.editKeyAnswer(next.id, "cannot type a menu choice")
        model.chooseKeyAnswer("obsolete", next.options.single().id)
        model.chooseKeyAnswer(next.id, "missing")
        model.submitKeyAnswer(next.id)
        runCurrent()
        assertEquals(listOf(answer), received)
        model.chooseKeyAnswer(next.id, next.options.single().id)
        runCurrent()
        model.chooseKeyAnswer(secondSecret.id, next.options.single().id)
        model.editKeyAnswer(secondSecret.id, answer)
        model.submitKeyAnswer(secondSecret.id)
        runCurrent()
        assertEquals(listOf(answer, next.options.single().id, answer), received)
        assertTrue(model.state.value.draftConnected)
        assertTrue(model.state.value.canSave)
        assertEquals(ProviderKeyInput.Idle, model.state.value.keyInput)
    }

    @Test
    fun aChangedLivePromptDoesNotReceiveThePreviewAnswer() = test { store ->
        val scenario = scenario()
        val preview = AuthPrompt("preview", "secret", "Access token")
        val live = preview.copy(id = "live", message = "Access token for a different account")
        val received = CompletableDeferred<String>()
        every { scenario.authentication.respond(any(), any()) } answers {
            val promptId = firstArg<String>()
            val value = secondArg<String>()
            if (scenario.auth.value.prompt?.id == promptId) {
                scenario.auth.value = scenario.auth.value.copy(prompt = null)
                received.complete(value)
            }
            Result.Success(Unit)
        }
        preview(scenario, preview)
        coEvery { scenario.authentication.signIn("added", "api_key", "draft") } coAnswers {
            try {
                scenario.auth.value = ProviderAuthState(running = true, prompt = live)
                received.await()
                val failure = "Account not available"
                scenario.auth.value = ProviderAuthState(error = failure)
                Result.Failure(failure)
            } finally {
                scenario.auth.value = ProviderAuthState()
            }
        }
        val model = editor(scenario, store)
        runCurrent()
        model.editKeyAnswer(preview.id, "another account")
        model.submitKeyAnswer(preview.id)
        runCurrent()
        val prompt = model.state.value.keyInput as ProviderKeyInput.Prompt
        assertTrue(prompt.active)
        assertTrue(prompt.answer.isEmpty())
        assertFalse(model.state.value.canChooseMethod)
        assertFalse(received.isCompleted)
        model.selectMethod("oauth")
        model.submitKeyAnswer(preview.id)
        model.connect { _, _ -> error("The active prompt handles the response") }
        runCurrent()
        assertFalse(received.isCompleted)

        val actualAnswer = "current account"
        model.editKeyAnswer(live.id, actualAnswer)
        model.submitKeyAnswer(live.id)
        runCurrent()
        assertEquals(actualAnswer, received.await())
        assertNotNull(model.state.value.error)
        assertFalse((model.state.value.keyInput as ProviderKeyInput.Prompt).active)
        assertEquals(ProviderEditorPhase.Editing, model.state.value.phase)
    }

    @Test
    fun cancellingWhileWaitingForTheProviderDoesNotStartAnotherConnection() = test { store ->
        val scenario = scenario(configured = true)
        coEvery { scenario.authentication.signIn("added", "api_key", any()) } returns Result.Success(Unit)
        val cancelled = CompletableDeferred<Unit>()
        coEvery { scenario.authentication.signIn("added", "api_key", "draft") } coAnswers {
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val model = editor(scenario, store)
        runCurrent()
        assertTrue(model.state.value.canSave)
        model.connect { _, _ -> error("API key setup stays within the editor") }
        runCurrent()
        assertEquals(ProviderKeyInput.Waiting, model.state.value.keyInput)
        assertFalse(model.state.value.canSave)
        assertTrue(model.state.value.handlesBack)
        model.connect { _, _ -> error("Authentication is already running") }
        var exits = 0
        model.requestBack { exits++ }
        runCurrent()
        assertTrue(cancelled.isCompleted)
        assertEquals(1, exits)
        coVerify(exactly = 1) { assertNotNull(scenario.authentication.signIn("added", "api_key", "draft")) }
        coVerify(exactly = 1) { assertNotNull(scenario.mock.discardProvider("draft")) }
    }

    @Test
    fun aConnectedDraftStaysInTheEditorWhenDiscardFails() = test { store ->
        val scenario = scenario()
        scenario.state.value = providerFixtureState(catalog().copy(connectedDraftId = "draft"))
        coEvery { scenario.mock.discardProvider("draft") } returns Result.Failure("Unable to discard draft")
        val model = editor(scenario, store)
        runCurrent()
        var exits = 0
        model.requestBack { exits++ }
        runCurrent()
        assertTrue(model.state.value.discard)
        model.dismissDiscard()
        runCurrent()
        assertFalse(model.state.value.discard)
        model.discard { exits++ }
        model.discard { exits++ }
        runCurrent()
        assertEquals(0, exits)
        assertEquals(ProviderEditorPhase.Editing, model.state.value.phase)
        assertTrue(model.state.value.draftConnected)
        assertNotNull(model.state.value.error)
        coVerify(exactly = 1) { assertNotNull(scenario.mock.discardProvider("draft")) }
    }

    private fun test(block: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            block(store)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    private fun editor(scenario: ProviderScenario, store: ViewModelStore, method: String = "api_key") =
        ProviderEditorViewModel(scenario.mock, scenario.authentication, SavedStateHandle(
            mapOf("provider" to "added", "authentication-method" to method, "draft-id" to "draft"),
        )).also { store.put("editor", it) }

    private fun scenario(configured: Boolean = false) = ProviderScenario().apply {
        state.value = providerFixtureState(catalog(configured))
        coEvery { mock.discardProvider(any()) } returns Result.Success(Unit)
    }

    private fun catalog(configured: Boolean = false): ProviderCatalog {
        val methods = listOf(
            ProviderMethod("api_key", "API key", "", true, configured = configured),
            ProviderMethod("oauth", "OAuth", "", true),
        )
        return ProviderCatalog(providers = listOf(ModelProvider("added", "Added", configured, methods, null)))
    }

    private fun preview(scenario: ProviderScenario, prompt: AuthPrompt) {
        coEvery { scenario.authentication.signIn("added", "api_key", match { it != "draft" }) } coAnswers {
            try {
                scenario.auth.value = ProviderAuthState(running = true, prompt = prompt)
                awaitCancellation()
            } finally {
                scenario.auth.value = ProviderAuthState()
            }
        }
    }
}
