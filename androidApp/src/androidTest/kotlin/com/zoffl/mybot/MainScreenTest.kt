package com.zoffl.mybot

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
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
        val second = Project("two", "Second project", "second", "session-two")
        var projects by mutableStateOf(ProjectsState(listOf(project, second), project.id))
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {},
                projects = projects, onSelectProject = { projects = projects.copy(selectedId = it) })
        }
        val chat = compose.onNodeWithText("Open chat").assertIsDisplayed()
        val row = compose.onNodeWithText("First project").assertIsDisplayed()
        assertTrue(chat.fetchSemanticsNode().boundsInRoot.bottom <= row.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("Second project").assertIsDisplayed()
        compose.onNode(hasText("Projects") and hasClickAction()).assertDoesNotExist()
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
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithContentDescription("Menu").assertDoesNotExist()
        compose.onRoot().performTouchInput { swipeRight() }
        compose.onNodeWithText("Settings").assertDoesNotExist()
        compose.onNodeWithText("Chat").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("Unsent prompt")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed().performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("Unsent prompt")
        closeSoftKeyboard()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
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
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("New project").assertDoesNotExist()
        compose.onNode(hasText("First project") and isSelectable()).assertDoesNotExist()
        pressBack()
        compose.onNodeWithText("First project").performClick()
        compose.onNodeWithText("Project mode").assertIsDisplayed()
        compose.onNodeWithText("First project").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithContentDescription("Menu").assertDoesNotExist()
        compose.onRoot().performTouchInput { swipeRight() }
        compose.onNodeWithText("Settings").assertDoesNotExist()
        compose.onNodeWithText("Chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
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
