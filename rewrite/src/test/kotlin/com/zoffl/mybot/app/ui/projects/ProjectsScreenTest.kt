package com.zoffl.mybot.app.ui.projects

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.zoffl.mybot.app.stateful.ProjectsState
import com.zoffl.mybot.app.ui.chat.ChatDestination
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProjectsScreenTest {
    private val composeRule = createComposeRule()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(
        object : TestWatcher() {
            override fun starting(description: Description) {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app, ComponentActivity::class.java),
                )
            }
        },
    ).around(composeRule)

    @Test
    fun rendersLoadingUnavailableEmptyAndProjectListStates() {
        val state = MutableStateFlow<ProjectsState>(ProjectsState.Loading)
        val opened = mutableListOf<ChatDestination>()
        val viewModel = mockViewModel(state)

        renderScreen(viewModel, onOpenChat = { opened += it })

        composeRule.onNodeWithText("Projects").assertIsDisplayed()
        composeRule.onNodeWithText("New project").assertIsNotEnabled()

        state.value = ProjectsState.Unavailable
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Could not load projects").assertIsDisplayed()
        composeRule.onNodeWithText("New project").assertIsNotEnabled()

        state.value = ProjectsState.Ready(emptyList())
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No projects yet").assertIsDisplayed()
        composeRule.onNodeWithText("New project").assertIsEnabled()

        state.value = ProjectsState.Ready(listOf("alpha", "beta"))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("alpha").assertIsDisplayed()
        composeRule.onNodeWithText("beta").assertIsDisplayed().performClick()
        assertEquals(listOf(ChatDestination("beta")), opened)
    }

    @Test
    fun createsProjectThroughDialogAndShowsErrorsWhileBusy() {
        val state = MutableStateFlow<ProjectsState>(ProjectsState.Ready(emptyList()))
        val firstCreate = MutableStateFlow<Result<String, String>?>(null)
        val secondCreate = MutableStateFlow<Result<String, String>?>(null)
        val results = ArrayDeque(listOf(firstCreate, secondCreate))
        val viewModel = mockViewModel(state, onCreate = { results.removeFirst().filterNotNull().first() })

        renderScreen(viewModel)

        composeRule.onNodeWithText("New project").performClick()
        composeRule.onNodeWithText("Folder name").assertIsDisplayed()
        composeRule.onNodeWithText("Create").assertIsNotEnabled()
        composeRule.onNodeWithText("Cancel").assertIsEnabled()

        composeRule.onNodeWithText("Folder name").performTextInput("   ")
        composeRule.onNodeWithText("Create").assertIsNotEnabled()

        composeRule.onNodeWithText("Folder name").performTextReplacement("bad/name")
        composeRule.onNodeWithText("Create").assertIsEnabled().performClick()
        composeRule.onNodeWithText("Create").assertIsNotEnabled()
        composeRule.onNodeWithText("Cancel").assertIsNotEnabled()
        composeRule.onNodeWithText("Folder name").assertIsNotEnabled()

        firstCreate.value = Result.Failure("Invalid folder name.")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Invalid folder name.").assertIsDisplayed()
        composeRule.onNodeWithText("Create").assertIsEnabled()
        composeRule.onNodeWithText("Cancel").assertIsEnabled()
        composeRule.onNodeWithText("Folder name").assertIsEnabled()

        composeRule.onNodeWithText("Folder name").performTextReplacement("demo")
        composeRule.onNodeWithText("Create").performClick()
        secondCreate.value = Result.Success("demo")
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Folder name").assertDoesNotExist()
        coVerify(exactly = 1) { viewModel.createProject("bad/name") }
        coVerify(exactly = 1) { viewModel.createProject("demo") }
    }

    @Test
    fun cancelsNewProjectDialogWithoutCreatingProject() {
        val state = MutableStateFlow<ProjectsState>(ProjectsState.Ready(emptyList()))
        val viewModel = mockViewModel(state)

        renderScreen(viewModel)

        composeRule.onNodeWithText("New project").performClick()
        composeRule.onNodeWithText("Folder name").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Folder name").assertDoesNotExist()
        coVerify(exactly = 0) { viewModel.createProject(any()) }
    }

    private fun mockViewModel(
        state: MutableStateFlow<ProjectsState>,
        onCreate: suspend (String) -> Result<String, String> = { Result.Success(it) },
    ): ProjectsViewModel = mockk {
        every { this@mockk.state } returns state
        coEvery { createProject(any()) } coAnswers { onCreate(firstArg()) }
    }

    private fun renderScreen(
        viewModel: ProjectsViewModel,
        onOpenChat: (ChatDestination) -> Unit = {},
    ) {
        composeRule.setContent {
            MaterialTheme {
                ProjectsScreen(
                    onOpenChat = onOpenChat,
                    viewModel = viewModel,
                )
            }
        }
    }
}
