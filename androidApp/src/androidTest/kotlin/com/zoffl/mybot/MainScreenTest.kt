package com.zoffl.mybot

import com.zoffl.mybot.search.SearchPreferences

import com.zoffl.mybot.result.Result

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.TestApp as App
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.zoffl.mybot.settings.BackupConnection

class MainScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun startsWithOpenChatAndProjectsEvenWhenAProjectIsSelected() {
        val project = Project("one", "First project", "first", "session-one")
        val second = Project("two", "Second project", "second", "session-two")
        var projects by mutableStateOf(ProjectsState(listOf(project, second), project.id))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog(), projects = projects)),
                onSend = {},
                onSelectProject = onSelectProject@{
                    projects = projects.copy(selectedId = it)
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        val chat = compose.onNodeWithText("Open chat").assertIsDisplayed()
        val row = compose.onNodeWithText("First project").assertIsDisplayed()
        assertTrue(chat.fetchSemanticsNode().boundsInRoot.bottom <= row.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("Second project").assertIsDisplayed()
        compose.onNodeWithText("Projects").assertDoesNotExist()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Chat").assertDoesNotExist()
        compose.onNodeWithText("Providers and models").assertIsDisplayed()
        compose.onNodeWithContentDescription("Menu").assertDoesNotExist()
        pressBack()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.onNodeWithText("Project mode").assertDoesNotExist()
        compose.runOnIdle { assertNull(projects.selectedId) }
    }

    @Test
    fun newlyOpenedChatOwnsAnIndependentDraft() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()
        compose.onRoot().performTouchInput { swipeRight() }
        compose.onNodeWithText("Settings").assertDoesNotExist()
        compose.onNodeWithText("Chat").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("Unsent prompt")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed().performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
        closeSoftKeyboard()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun projectOpensFromMainAndProjectsAreAbsentFromSettings() {
        val project = Project("one", "First project", "first", "session-one")
        var projects by mutableStateOf(ProjectsState(listOf(project)))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog(), projects = projects)),
                onSend = {},
                onSelectProject = onSelectProject@{
                    projects = projects.copy(selectedId = it)
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("New project").assertDoesNotExist()
        compose.onNodeWithText("First project").assertDoesNotExist()
        pressBack()
        compose.onNodeWithText("First project").performClick()
        compose.onNodeWithText("First project").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()
        compose.onRoot().performTouchInput { swipeRight() }
        compose.onNodeWithText("Settings").assertDoesNotExist()
        compose.onNodeWithText("Chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun settingsReturnsToMainWithToolbarAndSystemBack() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(authenticatedModelCatalog()) },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Device control").performClick()
        compose.onNodeWithText("Android debugging").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Connection").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun settingsPageSurvivesRestorationAndBackReturnsHome() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(authenticatedModelCatalog()) },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Connection").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun projectEntriesAreIndependentAndTheCurrentDraftSurvivesRestoration() {
        val first = Project("one", "First project", "first", "session-one")
        val second = Project("two", "Second project", "second", "session-two")
        var projects by mutableStateOf(ProjectsState(listOf(first, second)))
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog(), projects = projects)),
                onSend = {},
                onSelectProject = onSelectProject@{
                    projects = projects.copy(selectedId = it)
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithText("First project").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("First draft")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Second project").performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString(""))).performTextInput("Second draft")
        val selectedProjects = projects
        compose.runOnIdle { projects = ProjectsState() }
        compose.waitForIdle()
        compose.runOnIdle { projects = selectedProjects }
        compose.onNode(hasSetTextAction()).assertTextEquals("Second draft")
        compose.runOnIdle { projects = ProjectsState() }
        compose.waitForIdle()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { projects = selectedProjects }
        compose.onNodeWithText("Second project").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertTextEquals("Second draft")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("First project").performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Second project").performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
    }

    @Test
    fun failedProjectSelectionShowsItsOwnErrorAndCanBeRetried() {
        val project = Project("one", "First project", "first", "session-one")
        var projects by mutableStateOf(ProjectsState(listOf(project)))
        var fail = true
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog(), projects = projects)),
                onSend = {},
                onSelectProject = onSelectProject@{
                    if (fail) return@onSelectProject Result.Failure("Could not open the project.")
                    projects = projects.copy(selectedId = it)
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithText("First project").performClick()
        compose.onNodeWithText("Could not open the project.").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { fail = false }
        compose.onNodeWithText("First project").performClick()
        compose.onNodeWithText("First project").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.onNodeWithText("Could not open the project.").assertDoesNotExist()
    }
}
