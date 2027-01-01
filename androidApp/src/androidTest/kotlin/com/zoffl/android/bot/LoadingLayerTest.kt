package com.zoffl.android.bot

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.stateful.speech.DictationState

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery
import com.zoffl.android.bot.fixtures.fixtureChat
import com.zoffl.android.bot.stateful.chat.mockChatActions
import com.zoffl.android.bot.ui.chat.ChatViewModel
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.ui.chat.ChatScreen
import com.zoffl.android.bot.ui.components.LoadingPill
import com.zoffl.android.bot.ui.projects.NewProjectDialog
import com.zoffl.android.bot.ui.projects.NewProjectViewModel
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class LoadingLayerTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun chatOpeningUsesTheAppThemeBackground() {
        val service = TestComponents()
        val projectState = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.NotStarted()))
        val sessions = mockk<ProjectChats> {
            every { state } returns projectState
            every { rejectedPrompts } returns emptyFlow()
            every { setChatOpen(any(), any(), any()) } returns Unit
            coEvery { select(any()) } coAnswers { awaitCancellation() }
        }
        val background = Color.Magenta
        compose.setContent {
            val model = viewModel<ChatViewModel> {
                fixtureChat(SavedStateHandle(), "/workspace", service.sessions, mockChatActions({}, null, {}),
                    Result.Failure("Not open"), mockk<Dictation>(relaxed = true) {
                        every { state } returns MutableStateFlow(DictationState.Idle())
                    }, { Result.Failure("Unavailable") }, openingProjects = sessions)
            }
            MaterialTheme(colorScheme = lightColorScheme(background = background)) {
                ChatScreen(model = model)
            }
        }
        compose.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(1)
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        assertEquals(background, pixels[1, pixels.height / 2])
    }

    @Test
    fun projectSavingMatchesLightDialogBackground() {
        assertProjectSavingMatchesDialogBackground(lightColorScheme())
    }

    @Test
    fun projectSavingMatchesDarkDialogBackground() {
        assertProjectSavingMatchesDialogBackground(darkColorScheme())
    }

    private fun assertProjectSavingMatchesDialogBackground(colorScheme: ColorScheme) {
        val service = TestComponents(TestComponentState(
            providers = fixtureProvider(authenticatedModelCatalog()),
            device = fixtureDevice(true),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)),
            searchSettings = fixtureSearch("fixture"),
        ))
        val projects = mockk<ProjectChats> { coEvery { create(any(), any()) } coAnswers { awaitCancellation() } }
        compose.setContent {
            val model = viewModel {
                NewProjectViewModel(service.readiness, projects, mockAppAnalytics())
            }
            MaterialTheme(colorScheme = colorScheme) {
                NewProjectDialog({}, model = model)
            }
        }
        compose.onNodeWithText("Project name").performTextInput("Example")
        compose.onNodeWithText("Folder name").performTextInput("example")
        val dialog = compose.onRoot().captureToImage().toPixelMap()
        val background = dialog[dialog.width / 2, dialog.height - 2]
        assertEquals(colorScheme.surfaceContainerHigh, background)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Create").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(1)
        val covered = compose.onRoot().captureToImage().toPixelMap()
        assertEquals(background, covered[covered.width / 2, covered.height - 2])
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun settingsLoadingMatchesLightScreenBackground() {
        assertSettingsLoadingMatchesScreenBackground(lightColorScheme())
    }

    @Test
    fun settingsLoadingMatchesDarkScreenBackground() {
        assertSettingsLoadingMatchesScreenBackground(darkColorScheme())
    }

    private fun assertSettingsLoadingMatchesScreenBackground(colorScheme: ColorScheme) {
        var loading by mutableStateOf(false)
        compose.setContent {
            MaterialTheme(colorScheme = colorScheme) {
                SettingsPage(SettingsDestination.Home(), loading = loading) { }
            }
        }
        val screen = compose.onRoot().captureToImage().toPixelMap()
        val background = screen[1, screen.height / 2]
        assertEquals(colorScheme.background, background)
        assertEquals(colorScheme.background, screen[1, 1])
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { loading = true }
        compose.mainClock.advanceTimeByFrame()
        val covered = compose.onRoot().captureToImage().toPixelMap()
        assertEquals(background, covered[1, covered.height / 2])
        assertEquals(colorScheme.background, covered[1, 1])
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun loadingIndicatorFadesOutAndRetainsUnderlyingContent() {
        var loading by mutableStateOf(false)
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White, surface = Color.Black)) {
                Box(Modifier.size(200.dp).background(Color.Red)) {
                    var count by remember { mutableIntStateOf(0) }
                    Column {
                        Button(onClick = { count++ }) { Text("Increment") }
                        Text("Count $count")
                    }
                    LoadingPill(loading, label = "Loading", testTag = "loading-layer")
                }
            }
        }
        compose.onNodeWithText("Increment").performClick()
        compose.onNodeWithText("Count 1").assertTextEquals("Count 1")
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { loading = true }
        compose.mainClock.advanceTimeByFrame()
        compose.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(1)
        compose.onNodeWithTag("loading-layer").assertExists()
        compose.runOnIdle { loading = false }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(80)
        compose.onNodeWithTag("loading-layer").assertExists()
        compose.mainClock.advanceTimeBy(200)
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("Increment").performClick()
        compose.onNodeWithText("Count 2").assertTextEquals("Count 2")
    }
}
