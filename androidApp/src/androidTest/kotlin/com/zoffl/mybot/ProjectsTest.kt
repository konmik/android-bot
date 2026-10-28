package com.zoffl.mybot

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.espresso.Espresso.pressBack
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.ui.AppState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ProjectsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun createSelectAndClearProjects() {
        val first = Project("one", "First project", "first", "session-one")
        var projects by mutableStateOf(ProjectsState(listOf(first)))
        var cleared = false
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), projects = projects, providerCatalog = authenticatedModelCatalog())),
                onSend = {},
                loadProviders = { authenticatedModelCatalog() },
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) },
                onSelectProject = { projects = projects.copy(selectedId = it) },
                onCreateProject = { name, folder ->
                    assertEquals("Second project", name)
                    assertEquals("second", folder)
                    val second = Project("two", name, folder, "session-two")
                    projects = ProjectsState(projects.projects + second, second.id)
                    second.id
                },
                onClearProject = {
                    cleared = true
                    projects = projects.copy(projects = projects.projects.map {
                        if (it.id == projects.selectedId) it.copy(sessionId = "fresh-session") else it
                    })
                },
            )
        }
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNodeWithText("Project name").performTextInput("Second project")
        compose.onNodeWithText("Folder name").performTextInput("second")
        compose.onNodeWithText("Create").performClick()
        compose.onNodeWithText("Second project").assertIsDisplayed()
        compose.onNodeWithText("Project mode").assertDoesNotExist()
        compose.onNodeWithText("Ready").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("Draft to clear")
        compose.onNodeWithText("New").performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
        compose.runOnIdle { assertEquals(true, cleared) }
        closeSoftKeyboard()
        pressBack()
        compose.onNodeWithText("First project").performClick()
        compose.runOnIdle { assertEquals(first.id, projects.selectedId) }
    }
}
