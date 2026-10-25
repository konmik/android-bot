package com.zoffl.mybot

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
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
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.ui.App
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ProjectsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun createSelectAndClearProjects() {
        val first = Project("one", "First project", "first", "session-one")
        var projects by mutableStateOf(ProjectsState(listOf(first)))
        var cleared = false
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, deviceControlConnected = true, projects = projects,
                providerCatalog = authenticatedModelCatalog(), loadProviders = { authenticatedModelCatalog() },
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
                })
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

    @Test
    fun newChatStartsFreshAndPersistsItsSession() {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val sessions = ProjectSessions(application)
        try {
            runBlocking { sessions.select(null) }
            compose.waitUntil(60_000) { sessions.state.value.phase == ChatPhase.Ready || sessions.state.value.phase == ChatPhase.Failed }
            assertEquals(sessions.state.value.error, ChatPhase.Ready, sessions.state.value.phase)
            val previousId = sessions.chatSessionId
            val previousDirectory = File(application.filesDir, "linux/data/sessions/$previousId")
            compose.setContent {
                val state by sessions.state.collectAsState()
                val projects by sessions.projects.collectAsState()
                App(state, sessions::send, deviceControlConnected = true, projects = projects,
                    providerCatalog = authenticatedModelCatalog(), loadProviders = { authenticatedModelCatalog() },
                    onSelectProject = sessions::select, onClearProject = sessions::clear)
            }
            compose.onNodeWithText("Open chat").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("Old draft")
            compose.onNodeWithText("New").performClick()
            compose.waitUntil(60_000) {
                sessions.state.value.phase == ChatPhase.Failed ||
                    sessions.state.value.phase == ChatPhase.Ready && sessions.state.value.sessionId != previousId
            }
            assertEquals(sessions.state.value.error, ChatPhase.Ready, sessions.state.value.phase)
            val nextId = sessions.chatSessionId
            assertNotEquals(previousId, nextId)
            assertTrue(sessions.state.value.messages.isEmpty())
            assertTrue(previousDirectory.isDirectory)
            assertTrue(File(application.filesDir, "linux/data/sessions/$nextId").isDirectory)
            compose.onNode(hasSetTextAction()).assert(
                SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
            sessions.close()
            val reopened = ProjectSessions(application)
            try {
                val state = runBlocking {
                    reopened.select(null)
                    withTimeout(60_000) { reopened.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
                }
                assertEquals(state.error, ChatPhase.Ready, state.phase)
                assertEquals(nextId, reopened.chatSessionId)
            } finally { reopened.close() }
        } finally { sessions.close() }
    }
}
