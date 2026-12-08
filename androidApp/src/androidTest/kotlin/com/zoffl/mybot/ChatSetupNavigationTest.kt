package com.zoffl.mybot

import androidx.activity.ComponentActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatSetupNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun readyState() = TestComponentState(
        searchSettings = fixtureSearch("fixture"),
        chat = ChatState(phase = ChatPhase.Ready),
        providers = fixtureProvider(authenticatedModelCatalog()),
        device = fixtureDevice(true),
        credentialStatus = storedScreenCredential(),
    )

    @Test
    fun incompleteSetupRejectsInitialChatWithoutOpeningItsSession() {
        val service = TestComponents(readyState().copy(device = Readiness.NotSetUp))
        val selections = mutableListOf<String?>()
        compose.setContent {
            TestApp(components = service, onSend = {}, initialDestination = Destination.Chat(),
                onSelectProject = { selections += it; Result.Success(Unit) })
        }
        compose.onNodeWithText("Set up device control").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { assertTrue(selections.isEmpty()); service.update { it.copy(device = fixtureDevice(true)) } }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { assertTrue(selections.isEmpty()) }
    }

    @Test
    fun notificationWithIncompleteSetupStaysOnHomeAndDoesNotOpenLater() {
        val service = TestComponents(readyState().copy(device = Readiness.NotSetUp))
        val requests = Channel<Destination.Chat>(Channel.UNLIMITED)
        val navigation = requests.receiveAsFlow()
        val selections = mutableListOf<String?>()
        compose.setContent {
            TestApp(components = service, onSend = {}, navigationRequests = navigation,
                onSelectProject = { selections += it; Result.Success(Unit) })
        }
        compose.runOnIdle { requests.trySend(Destination.Chat()).getOrThrow() }
        compose.onNodeWithText("Set up device control").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { assertTrue(selections.isEmpty()); service.update { it.copy(device = fixtureDevice(true)) } }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { assertTrue(selections.isEmpty()) }
        compose.runOnIdle { requests.trySend(Destination.Chat()).getOrThrow() }
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf<String?>(null), selections) }
    }

    @Test
    fun losingSetupLeavesChatAndReadinessDoesNotReopenIt() {
        val service = TestComponents(readyState())
        val selections = mutableListOf<String?>()
        compose.setContent {
            TestApp(components = service, onSend = {},
                onSelectProject = { selections += it; Result.Success(Unit) })
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { service.update { it.copy(device = Readiness.NotSetUp) } }
        compose.onNodeWithText("Set up device control").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { service.update { it.copy(device = fixtureDevice(true)) } }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf<String?>(null), selections) }
    }

    @Test
    fun restoringChatWithIncompleteSetupDoesNotRecreateChat() {
        val service = TestComponents(readyState())
        val restoration = StateRestorationTester(compose)
        val selections = mutableListOf<String?>()
        restoration.setContent {
            DisposableEffect(Unit) {
                onDispose { service.update { it.copy(device = Readiness.NotSetUp) } }
            }
            TestApp(components = service, onSend = {},
                onSelectProject = { selections += it; Result.Success(Unit) })
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf<String?>(null), selections) }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Set up device control").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { service.update { it.copy(device = fixtureDevice(true)) } }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf<String?>(null), selections) }
    }
}
