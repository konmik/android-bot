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
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.TestApp as App
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ProjectsTest {
    @get:Rule
    val compose = createComposeRule()

    private fun closeDialogKeyboard() {
        onView(isRoot()).inRoot(isDialog()).perform(ViewActions.closeSoftKeyboard())
    }

    @Test
    fun defaultBackDismissesTheNewProjectAndItCanBeOpenedAgain() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready),
                    deviceControlConnected = true, credentialStatus = storedScreenCredential(),
                    providerCatalog = authenticatedModelCatalog())),
                onSend = {}, loadProviders = { Result.Success(authenticatedModelCatalog()) },
            )
        }
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNodeWithText("Project name").assertIsDisplayed()
        closeDialogKeyboard()
        pressBack()
        compose.onNodeWithText("Project name").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNodeWithText("Project name").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Project name").assertDoesNotExist()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNodeWithText("Project name").assertIsDisplayed()
        closeDialogKeyboard()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun backCannotDismissProjectCreationWhileItIsWriting() {
        val created = CompletableDeferred<Unit>()
        val project = Project("created", "Created project", "created", "session-created")
        var projects by mutableStateOf(ProjectsState())
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready),
                    deviceControlConnected = true, credentialStatus = storedScreenCredential(),
                    providerCatalog = authenticatedModelCatalog(), projects = projects)),
                onSend = {},
                onCreateProject = onCreateProject@{ _, _ ->
                    Result.Success(run {
                        created.await()
                        projects = ProjectsState(listOf(project), project.id)
                        project.id
                    })
                },
            )
        }
        try {
            compose.onNodeWithContentDescription("New project").performClick()
            compose.onNodeWithText("Project name").performTextInput("Created project")
            compose.onNodeWithText("Folder name").performTextInput("created")
            compose.onNodeWithText("Create").performClick()
            closeDialogKeyboard()
            pressBack()
            compose.onNodeWithText("Project name").assertIsDisplayed()
            compose.runOnIdle { created.complete(Unit) }
            compose.onNodeWithText("Created project").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").assertIsDisplayed()
            compose.onNodeWithText("Project name").assertDoesNotExist()
        } finally { created.cancel() }
    }

    @Test
    fun createSelectAndClearProjects() {
        val first = Project("one", "First project", "first", "session-one")
        var projects by mutableStateOf(ProjectsState(listOf(first)))
        var cleared = false
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), projects = projects, providerCatalog = authenticatedModelCatalog())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(authenticatedModelCatalog()) },
                onSelectProject = onSelectProject@{
                    projects = projects.copy(selectedId = it)
                    Result.Success(Unit)
                },
                onCreateProject = onCreateProject@{ name, folder ->
                    Result.Success(run {
                        assertEquals("Second project", name)
                        assertEquals("second", folder)
                        val second = Project("two", name, folder, "session-two")
                        projects = ProjectsState(projects.projects + second, second.id)
                        second.id
                    })
                },
                onClearProject = onClearProject@{
                    cleared = true
                    projects = projects.copy(projects = projects.projects.map {
                        if (it.id == projects.selectedId) it.copy(sessionId = "fresh-session") else it
                    })
                    Result.Success(Unit)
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
