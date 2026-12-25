package com.zoffl.android.bot

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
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

class GrantPermissionsCardTest {
    @get:Rule val compose = createComposeRule()

    @Test fun permissionCardIsFirstAndUsableWhileOtherSetupLoads() {
        val components = TestComponents(TestComponentState(
            permissions = AppPermissionState(listOf(AppPermission.Notifications)),
            providers = Readiness.Loading,
        ))
        compose.setContent { TestApp(components = components, onSend = {}, loadProviders = { awaitCancellation() }) }
        val permissions = compose.onNodeWithText("Grant permissions").assertIsDisplayed()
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
        compose.onNodeWithText("Grant permissions").assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
        compose.runOnIdle { components.update { it.copy(permissions = AppPermissionState(emptyList())) } }
        compose.onNodeWithText("Grant permissions").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertIsDisplayed()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { components.update { it.copy(permissions = AppPermissionState(listOf(AppPermission.Microphone))) } }
        compose.onNodeWithText("Grant permissions").assertIsDisplayed()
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
        compose.onNodeWithText("Grant permissions").assertIsDisplayed()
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
