package com.zoffl.android.bot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.fixtureProviderAuth
import com.zoffl.android.bot.gateway.links.AndroidLinkLauncher
import com.zoffl.android.bot.gateway.links.LinkOpenError
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthCopyFeedback
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthStage
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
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
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderAuthFailureTest {
    private class InteractionScenario {
        var browser: suspend (String) -> Result<Unit, LinkOpenError> = { Result.Success(Unit) }
        var clipboard: suspend (String) -> Result<Unit, String> = { Result.Success(Unit) }
        val browserMock = mockk<AndroidLinkLauncher> {
            coEvery { openBrowser(any()) } coAnswers { browser(firstArg()) }
        }
        val clipboardMock = mockk<AndroidClipboard> {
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
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browserMock, interaction.clipboardMock, "provider", "key")
        store.put("auth", model)
        runCurrent()
        assertEquals(UiText.Literal("Catalogue unavailable"), assertIs<ProviderAuthStage.Failed>(model.state.value.stage).error)
        assertEquals(0, signIns)
    }

    @Test
    fun rejectedAuthenticationReportsTheFailureWithoutCompletion() = test { store ->
        val session = ProviderScenario()
        session.loginAction = { _, _ -> Result.Failure("Credentials rejected") }
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browserMock, interaction.clipboardMock, "provider", "key")
        store.put("auth", model)
        runCurrent()
        val state = model.state.value
        val failed = assertIs<ProviderAuthStage.Failed>(state.stage)
        assertEquals("provider", state.providerName)
        assertEquals(UiText.Literal("Credentials rejected"), failed.error)
    }

    @Test
    fun unexpectedAuthenticationFailureUsesTheAvailableMessage() = test { store ->
        val session = ProviderScenario()
        session.loginAction = { _, _ -> throw IllegalStateException("Provider process stopped") }
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browserMock, interaction.clipboardMock, "provider", "key")
        store.put("auth", model)
        runCurrent()
        assertEquals(UiText.Literal("Provider process stopped"), assertIs<ProviderAuthStage.Failed>(model.state.value.stage).error)
    }

    @Test
    fun anUnexpectedFailureWithoutAMessageStillExplainsTheFailedSignIn() = test { store ->
        val session = ProviderScenario()
        session.loginAction = { _, _ -> throw IllegalStateException() }
        val interaction = InteractionScenario()
        val model = fixtureProviderAuth(session.mock, session.authentication, interaction.browserMock, interaction.clipboardMock, "provider", "key")
        store.put("auth", model)
        runCurrent()
        assertEquals(UiText.Resource(R.string.provider_auth_failed), assertIs<ProviderAuthStage.Failed>(model.state.value.stage).error)
    }

    @Test
    fun browserFailuresReturnTheirErrorWithoutEndingAuthentication() = test { store ->
        val interaction = InteractionScenario()
        val scenario = ProviderScenario()
        val model = fixtureProviderAuth(scenario.mock, scenario.authentication, interaction.browserMock, interaction.clipboardMock, "provider", "oauth")
        store.put("auth", model)
        runCurrent()
        scenario.auth.value = ProviderAuthState.Active(url = "https://example.test/sign-in", sessionToken = scenario.activeSessionToken!!)
        runCurrent()
        interaction.browser = { Result.Failure(LinkOpenError.BrowserUnavailable) }
        model.openBrowserAndCopyCode("https://example.test/sign-in")
        runCurrent()
        assertEquals(UiText.Resource(R.string.provider_auth_open_browser_error), assertIs<ProviderAuthStage.Active>(model.state.value.stage).urlAction?.browserError)
        interaction.browser = { throw IllegalStateException("Activity unavailable") }
        model.openBrowserAndCopyCode("https://example.test/sign-in")
        runCurrent()
        assertEquals(UiText.Resource(R.string.provider_auth_open_browser_error), assertIs<ProviderAuthStage.Active>(model.state.value.stage).urlAction?.browserError)
        assertFalse(model.state.value.stage is ProviderAuthStage.Finished)
    }

    @Test
    fun clipboardFailureReturnsTheGatewayError() = test { store ->
        val interaction = InteractionScenario()
        interaction.clipboard = { Result.Failure("Clipboard unavailable") }
        val scenario = ProviderScenario()
        val model = fixtureProviderAuth(scenario.mock, scenario.authentication, interaction.browserMock, interaction.clipboardMock, "provider", "oauth")
        store.put("auth", model)
        runCurrent()
        scenario.auth.value = ProviderAuthState.Active(url = "https://example.test/sign-in", sessionToken = scenario.activeSessionToken!!)
        runCurrent()
        model.copyUrl("https://example.test/sign-in")
        runCurrent()
        assertEquals(
            ProviderAuthCopyFeedback.Failed(UiText.Literal("Clipboard unavailable")),
            assertIs<ProviderAuthStage.Active>(model.state.value.stage).urlAction?.copyFeedback,
        )
    }

    @Test
    fun copyingTheUrlWritesTheValueToTheClipboard() = test { store ->
        var copied: String? = null
        val interaction = InteractionScenario()
        interaction.clipboard = { copied = it; Result.Success(Unit) }
        val scenario = ProviderScenario()
        val model = fixtureProviderAuth(scenario.mock, scenario.authentication, interaction.browserMock, interaction.clipboardMock, "provider", "oauth")
        store.put("auth", model)
        runCurrent()
        scenario.auth.value = ProviderAuthState.Active(url = "https://example.test/sign-in", sessionToken = scenario.activeSessionToken!!)
        runCurrent()
        model.copyUrl("https://example.test/sign-in")
        runCurrent()
        assertEquals("https://example.test/sign-in", copied)
        assertEquals(
            ProviderAuthCopyFeedback.Copied(UiText.Resource(R.string.provider_auth_url_copied)),
            assertIs<ProviderAuthStage.Active>(model.state.value.stage).urlAction?.copyFeedback,
        )
    }
}
