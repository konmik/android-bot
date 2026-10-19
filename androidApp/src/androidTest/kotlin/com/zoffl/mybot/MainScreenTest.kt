package com.zoffl.mybot

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.ui.App
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MainScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun startsWithOpenChatAndProjectsEvenWhenAProjectIsSelected() {
        val project = Project("one", "First project", "first", "session-one")
        var projects by mutableStateOf(ProjectsState(listOf(project), project.id))
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {},
                projects = projects, onSelectProject = { projects = projects.copy(selectedId = it) })
        }
        val chat = compose.onNodeWithText("Open chat").assertIsDisplayed()
        val row = compose.onNodeWithText("First project").assertIsDisplayed()
        assertTrue(chat.fetchSemanticsNode().boundsInRoot.bottom <= row.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Chat").assertIsNotSelected().performClick()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.onNodeWithText("Project mode").assertDoesNotExist()
        compose.runOnIdle { assertNull(projects.selectedId) }
    }

    @Test
    fun openChatReturnsToMainAndRestoresItsDraft() {
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {},
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) })
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Unsent prompt")
        closeSoftKeyboard()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed().performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("Unsent prompt")
    }

    @Test
    fun projectOpensFromMainAndProjectsAreAbsentFromDrawer() {
        val project = Project("one", "First project", "first", "session-one")
        var projects by mutableStateOf(ProjectsState(listOf(project)))
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {},
                projects = projects, onSelectProject = { projects = projects.copy(selectedId = it) },
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) })
        }
        compose.onNodeWithText("First project").performClick()
        compose.onNodeWithText("Project mode").assertIsDisplayed()
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("New project").assertDoesNotExist()
        compose.onNodeWithText("Projects").assertDoesNotExist()
        compose.onNode(hasText("First project") and isSelectable()).assertDoesNotExist()
        pressBack()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun settingsReturnsToMainAfterCancelAndBack() {
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {},
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) })
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Settings").performClick()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }
}
