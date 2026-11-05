package com.zoffl.mybot

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class GrantPermissionsCardTest {
    @get:Rule val compose = createComposeRule()

    @Test fun permissionCardIsFirstAndUsableWhileOtherSetupLoads() {
        val components = TestComponents(TestComponentState(
            permissions = AppPermissionState(listOf(AppPermission.Notifications)),
            providers = Readiness.Loading,
        ))
        compose.setContent { TestApp(components = components, onSend = {}, loadProviders = { awaitCancellation() }) }
        val permissions = compose.onNodeWithText("Grant Permissions").assertIsDisplayed()
        val device = compose.onNodeWithText("Let ${BuildConfig.APP_NAME} control your phone").assertIsDisplayed()
        assertTrue(permissions.fetchSemanticsNode().boundsInRoot.bottom < device.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("Grant").assertIsEnabled()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
    }

    @Test fun actualGrantEnablesChatAndRevocationReturnsToThePermissionCard() {
        val components = readyComponents()
        compose.setContent { TestApp(components = components, onSend = {}) }
        compose.onNodeWithText("Grant Permissions").assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
        compose.runOnIdle { components.update { it.copy(permissions = AppPermissionState(emptyList())) } }
        compose.onNodeWithText("Grant Permissions").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertIsDisplayed()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { components.update { it.copy(permissions = AppPermissionState(listOf(AppPermission.Microphone))) } }
        compose.onNodeWithText("Grant Permissions").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
    }

    @Test fun notificationChatReturnsToGrantCardWithoutStartingTheBot() {
        val project = Project("bot", "Permission bot", "bot", "bot-session")
        val components = readyComponents().apply { update { it.copy(projects = ProjectsState(listOf(project))) } }
        val requests = Channel<Destination.Chat>(Channel.UNLIMITED)
        val navigation = requests.receiveAsFlow()
        requests.trySend(Destination.Chat(project.id)).getOrThrow()
        var selections = 0
        compose.setContent {
            TestApp(components = components, onSend = {}, navigationRequests = navigation,
                onSelectProject = { selections++; Result.Success(Unit) })
        }
        compose.onNodeWithText("Grant Permissions").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, selections) }
        compose.runOnIdle { components.update { it.copy(permissions = AppPermissionState(emptyList())) } }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, selections) }
    }

    private fun readyComponents() = TestComponents(TestComponentState(
        searchSettings = fixtureSearch("fixture"),
        chat = ChatState(phase = ChatPhase.Ready),
        device = fixtureDevice(true),
        credentialStatus = storedScreenCredential(),
        providers = fixtureProvider(authenticatedModelCatalog()),
        permissions = AppPermissionState(listOf(AppPermission.Notifications)),
    ))
}
