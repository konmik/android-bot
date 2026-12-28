package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class GrantPermissionsCardTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test fun permissionCardIsFirstAndUsableWhileOtherSetupLoads() {
        val components = TestComponents(TestComponentState(
            permissions = AppPermissionState(listOf(AppPermission.Notifications)),
            providers = Readiness.Loading,
        ))
        compose.setContent { TestApp(components = components, onSend = {}, loadProviders = { awaitCancellation() }) }
        val permissions = compose.onNode(hasText("Grant permissions") and hasClickAction().not()).assertIsDisplayed()
        val device = compose.onNodeWithText("Let bots control your phone").assertIsDisplayed()
        assertTrue(permissions.fetchSemanticsNode().boundsInRoot.bottom < device.fetchSemanticsNode().boundsInRoot.top)
        compose.onNode(hasText("Grant permissions") and hasClickAction()).assertIsEnabled()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
    }

    @Test fun actualGrantEnablesChatAndRevocationReturnsToThePermissionCard() {
        val components = readyComponents()
        compose.setContent { TestApp(components = components, onSend = {}) }
        compose.onNode(hasText("Grant permissions") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
        compose.runOnIdle { components.update { it.copy(permissions = AppPermissionState(emptyList())) } }
        compose.onNode(hasText("Grant permissions") and hasClickAction()).assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertIsDisplayed()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { components.update { it.copy(permissions = AppPermissionState(listOf(AppPermission.Microphone))) } }
        compose.onNode(hasText("Grant permissions") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
    }

    @Test fun notificationChatReturnsToGrantCardWithoutStartingTheBot() {
        val project = Project("Permission bot", "bot")
        val components = readyComponents().apply { update { it.copy(projects = ProjectsState(listOf(project))) } }
        var selections = 0
        compose.setContent {
            TestApp(components = components, onSend = {}, initialDestination = Destination.Chat(project.folder),
                onSelectProject = { selections++; Result.Success(Unit) })
        }
        compose.onNode(hasText("Grant permissions") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, selections) }
        compose.runOnIdle { components.update { it.copy(permissions = AppPermissionState(emptyList())) } }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, selections) }
    }

    private fun readyComponents() = TestComponents(TestComponentState(
        searchSettings = fixtureSearch("fixture"),
        chat = ChatState.Ready(),
        device = fixtureDevice(true),
        credentialStatus = storedScreenCredential(),
        providers = fixtureProvider(authenticatedModelCatalog()),
        permissions = AppPermissionState(listOf(AppPermission.Notifications)),
    ))
}
