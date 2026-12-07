package com.zoffl.mybot

import kotlinx.coroutines.flow.emptyFlow

import com.zoffl.mybot.ui.chat.DictationState

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery
import com.zoffl.mybot.fixtures.fixtureChat
import com.zoffl.mybot.fixtures.mockSearch
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.chat.DictationSession
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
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
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.CreateProject
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.ui.chat.ChatScreen
import com.zoffl.mybot.ui.components.LoadingLayer
import com.zoffl.mybot.ui.projects.NewProjectDialog
import com.zoffl.mybot.ui.projects.NewProjectViewModel
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsPage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LoadingLayerTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun chatOpeningUsesTheAppThemeBackground() {
        val service = TestComponents()
        val projectState = MutableStateFlow(ProjectChatsState(ProjectsState(), ChatState()))
        val sessions = mockk<ProjectChats> {
            every { state } returns projectState
            coEvery { select(any()) } coAnswers { awaitCancellation() }
            every { context(any()) } returns Result.Failure("Not open")
        }
        val background = Color.Magenta
        compose.setContent {
            val model = viewModel<ChatViewModel> {
                fixtureChat(SavedStateHandle(), "/workspace", service.sessions, service.readiness, mockChatActions({}, null, {}),
                    Result.Failure("Not open"), mockk<DictationSession>(relaxed = true) {
                        every { state } returns MutableStateFlow(DictationState())
                        every { transcripts } returns emptyFlow()
                    }, { false }, { Result.Failure("Unavailable") }, openingProjects = sessions,
                    search = mockSearch(service.search) { awaitCancellation() })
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
        val create = mockk<CreateProject> { coEvery { this@mockk.invoke(any(), any()) } coAnswers { awaitCancellation() } }
        compose.setContent {
            val model = viewModel {
                NewProjectViewModel(SavedStateHandle(mapOf("project-name" to "Example", "project-folder" to "example")), service.readiness, create)
            }
            MaterialTheme(colorScheme = colorScheme) {
                NewProjectDialog({}, {}, model = model)
            }
        }
        val dialog = compose.onRoot().captureToImage().toPixelMap()
        val background = dialog[dialog.width / 2, 1]
        assertEquals(colorScheme.surfaceContainerHigh, background)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Create").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(1)
        val covered = compose.onRoot().captureToImage().toPixelMap()
        assertEquals(background, covered[covered.width / 2, 1])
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
    fun opaqueProgressFadesCompletelyAndRetainsTheCoveredContent() {
        var loading by mutableStateOf(false)
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White, surface = Color.Black)) {
                Box(Modifier.size(200.dp).background(Color.Red)) {
                    var count by remember { mutableIntStateOf(0) }
                    Column {
                        Button(onClick = { count++ }) { Text("Increment") }
                        Text("Count $count")
                    }
                    LoadingLayer(loading, Modifier.matchParentSize())
                }
            }
        }
        compose.onNodeWithText("Increment").performClick()
        compose.onNodeWithText("Count 1").assertTextEquals("Count 1")
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { loading = true }
        compose.mainClock.advanceTimeByFrame()
        compose.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(1)
        assertEquals(Color.White, compose.onRoot().captureToImage().toPixelMap()[1, 1])
        compose.onNodeWithText("Increment").performTouchInput { click() }
        compose.onNodeWithText("Count 1").assertTextEquals("Count 1")
        compose.runOnIdle { loading = false }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(80)
        val fading = compose.onRoot().captureToImage().toPixelMap()[1, 1]
        assertTrue(fading.green > 0f && fading.green < 1f)
        compose.mainClock.advanceTimeBy(200)
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        assertEquals(Color.Red, compose.onRoot().captureToImage().toPixelMap()[1, 1])
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("Increment").performClick()
        compose.onNodeWithText("Count 2").assertTextEquals("Count 2")
    }
}
