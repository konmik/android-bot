package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.activity.ComponentActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.openChatFromNotification
import com.zoffl.android.bot.ui.rememberAppBackStack
import com.zoffl.android.bot.util.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ChatSetupNavigationTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    private fun readyState() = TestComponentState(
        searchSettings = fixtureSearch("fixture"),
        chat = ChatState.Ready(),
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
        lateinit var backStack: NavBackStack<NavKey>
        val selections = mutableListOf<String?>()
        compose.setContent {
            backStack = rememberAppBackStack()
            TestApp(components = service, onSend = {}, backStack = backStack,
                onSelectProject = { selections += it; Result.Success(Unit) })
        }
        compose.runOnIdle { backStack.openChatFromNotification(Destination.Chat()) }
        compose.onNodeWithText("Set up device control").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { assertTrue(selections.isEmpty()); service.update { it.copy(device = fixtureDevice(true)) } }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { assertTrue(selections.isEmpty()) }
        compose.runOnIdle { backStack.openChatFromNotification(Destination.Chat()) }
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
