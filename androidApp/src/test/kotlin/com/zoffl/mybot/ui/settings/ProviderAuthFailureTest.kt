package com.zoffl.mybot.ui.settings

import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery

import com.zoffl.mybot.fixtures.fixtureProviderAuth
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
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
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderAuthFailureTest {
    private class InteractionScenario {
        var browser: (String) -> Result<Unit, String> = { Result.Success(Unit) }
        var clipboard: suspend (String) -> Result<Unit, String> = { Result.Success(Unit) }
        val mock = mockk<AndroidProviderInteraction> {
            every { openBrowser(any()) } answers { browser(firstArg()) }
            coEvery { copy(any()) } coAnswers { clipboard(firstArg()) }
        }
    }

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try { action(store) } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test
    fun catalogueFailureDoesNotStartAuthentication() = test { store ->
        val session = ProviderScenario()
        session.loadAction = { Result.Failure("Catalogue unavailable") }
        var signIns = 0
        session.loginAction = { _, _ -> signIns++; error("Unexpected sign-in") }
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "key")
        store.put("auth", model)
        model.signIn()
        runCurrent()
        assertEquals("Catalogue unavailable", model.state.value.error)
        assertEquals(0, signIns)
        assertFalse(model.state.value.finished)
    }

    @Test
    fun rejectedAuthenticationReportsTheFailureWithoutCompletion() = test { store ->
        val session = ProviderScenario()
        session.loginAction = { _, _ -> Result.Failure("Credentials rejected") }
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "key")
        store.put("auth", model)
        model.signIn()
        runCurrent()
        assertEquals("provider", model.state.value.providerName)
        assertEquals("Credentials rejected", model.state.value.error)
        assertFalse(model.state.value.finished)
    }

    @Test
    fun unexpectedAuthenticationFailureUsesTheAvailableMessage() = test { store ->
        val session = ProviderScenario()
        session.loginAction = { _, _ -> throw IllegalStateException("Provider process stopped") }
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "key")
        store.put("auth", model)
        model.signIn()
        runCurrent()
        assertEquals("Provider process stopped", model.state.value.error)
        assertFalse(model.state.value.finished)
    }

    @Test
    fun anUnexpectedFailureWithoutAMessageStillExplainsTheFailedSignIn() = test { store ->
        val session = ProviderScenario()
        session.loginAction = { _, _ -> throw IllegalStateException() }
        val model = fixtureProviderAuth(session.mock, session.authentication, InteractionScenario().mock, "provider", "key")
        store.put("auth", model)
        model.signIn()
        runCurrent()
        assertEquals("Sign-in failed.", model.state.value.error)
    }

    @Test
    fun browserFailuresRemainVisibleWhileTheAuthenticationPromptIsAvailable() = test { store ->
        val interaction = InteractionScenario()
        val scenario = ProviderScenario()
        val model = fixtureProviderAuth(scenario.mock, scenario.authentication, interaction.mock, "provider", "oauth")
        store.put("auth", model)
        interaction.browser = { Result.Failure("No browser installed") }
        model.openBrowser("https://example.test/sign-in")
        assertEquals("No browser installed", model.state.value.linkError)
        interaction.browser = { throw IllegalStateException("Activity unavailable") }
        model.openBrowser("https://example.test/sign-in")
        assertEquals("Could not open the browser.", model.state.value.linkError)
        assertFalse(model.state.value.finished)
    }

    @Test
    fun clipboardFailureDoesNotClaimThatTheCodeWasCopied() = test { store ->
        val interaction = InteractionScenario()
        interaction.clipboard = { Result.Failure("Clipboard unavailable") }
        val scenario = ProviderScenario()
        val model = fixtureProviderAuth(scenario.mock, scenario.authentication, interaction.mock, "provider", "oauth")
        store.put("auth", model)
        model.copyCode("ABCD")
        runCurrent()
        assertEquals("Clipboard unavailable", model.state.value.linkError)
        assertNull(model.state.value.copyStatus)
    }

    @Test
    fun copyingTheUrlReportsTheValueThatWasWrittenToTheClipboard() = test { store ->
        var copied: String? = null
        val interaction = InteractionScenario()
        interaction.clipboard = { copied = it; Result.Success(Unit) }
        val scenario = ProviderScenario()
        val model = fixtureProviderAuth(scenario.mock, scenario.authentication, interaction.mock, "provider", "oauth")
        store.put("auth", model)
        model.copyUrl("https://example.test/sign-in")
        runCurrent()
        assertEquals("https://example.test/sign-in", copied)
        assertEquals("URL copied to clipboard", model.state.value.copyStatus)
    }
}
