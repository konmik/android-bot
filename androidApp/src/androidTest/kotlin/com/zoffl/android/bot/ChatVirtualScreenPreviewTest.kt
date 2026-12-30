package com.zoffl.android.bot

import android.view.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.ChatTestScreen as ChatScreen
import com.zoffl.android.bot.gateway.device.VIRTUAL_SCREEN_PREVIEW_LINEAR_SCALE
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.device.VirtualScreenPreview
import com.zoffl.android.bot.stateful.device.VirtualScreenPreviewState
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatVirtualScreenPreviewTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun buttonTogglesOneEighthScalePreviewPanelAndRendersStates() {
        val previewState = MutableStateFlow<VirtualScreenPreviewState>(VirtualScreenPreviewState.Hidden)
        val attachedSurfaces = CopyOnWriteArrayList<Surface>()
        val detachedSurfaces = CopyOnWriteArrayList<Surface>()
        val preview = mockk<VirtualScreenPreview> {
            every { state } returns previewState
            every { toggle() } answers {
                previewState.value = if (previewState.value is VirtualScreenPreviewState.Hidden) {
                    VirtualScreenPreviewState.Inactive
                } else {
                    VirtualScreenPreviewState.Hidden
                }
            }
            every { hide() } answers {
                previewState.value = VirtualScreenPreviewState.Hidden
            }
            every { attachSurface(any()) } answers {
                attachedSurfaces += firstArg<Surface>()
            }
            every { detachSurface(any()) } answers {
                detachedSurfaces += firstArg<Surface>()
            }
        }
        compose.setContent {
            ChatScreen(ChatState.Ready(), {}, virtualScreenPreview = preview)
        }

        val button = compose.onNodeWithContentDescription("Virtual screen preview")
        button.assertIsDisplayed()
        button.assertIsNotSelected()
        compose.onNodeWithContentDescription("Virtual screen preview panel").assertDoesNotExist()

        button.performClick()
        compose.waitForIdle()
        button.assertIsSelected()
        compose.onNodeWithContentDescription("Virtual screen preview panel").assertIsDisplayed()
        compose.onNodeWithContentDescription("Virtual screen preview surface").assertIsDisplayed()
        compose.onNodeWithText("Virtual screen inactive").assertIsDisplayed()
        compose.waitUntil(5_000L) { attachedSurfaces.isNotEmpty() }

        val metrics = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics
        val density = metrics.density
        val rowWidthDp = (metrics.widthPixels / density) - 14f
        val expectedWidthDp = rowWidthDp * VIRTUAL_SCREEN_PREVIEW_LINEAR_SCALE.toFloat()
        val bounds = compose.onNodeWithContentDescription("Virtual screen preview panel").fetchSemanticsNode().boundsInRoot
        assertEquals(expectedWidthDp, bounds.width / density, 3f)
        assertEquals(expectedWidthDp * (20f / 9f), bounds.height / density, 3f)

        compose.runOnIdle {
            previewState.value = VirtualScreenPreviewState.Active(180, 320, 1L)
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Virtual screen preview surface").assertIsDisplayed()
        compose.onNodeWithText("Virtual screen inactive").assertDoesNotExist()

        compose.runOnIdle {
            previewState.value = VirtualScreenPreviewState.Disconnected
        }
        compose.waitForIdle()
        compose.onNodeWithText("Device control disconnected").assertIsDisplayed()

        button.performClick()
        compose.waitForIdle()
        button.assertIsNotSelected()
        compose.onNodeWithContentDescription("Virtual screen preview panel").assertDoesNotExist()
        compose.waitUntil(5_000L) { attachedSurfaces.all { detachedSurfaces.contains(it) } }
        assertTrue(detachedSurfaces.isNotEmpty())
    }

    @Test
    fun togglingPreviewDoesNotScrollChatMessages() {
        val previewState = MutableStateFlow<VirtualScreenPreviewState>(VirtualScreenPreviewState.Hidden)
        val preview = mockk<VirtualScreenPreview> {
            every { state } returns previewState
            every { toggle() } answers {
                previewState.value = if (previewState.value is VirtualScreenPreviewState.Hidden) {
                    VirtualScreenPreviewState.Inactive
                } else {
                    VirtualScreenPreviewState.Hidden
                }
            }
            every { hide() } answers {
                previewState.value = VirtualScreenPreviewState.Hidden
            }
            every { attachSurface(any()) } returns Unit
            every { detachSurface(any()) } returns Unit
        }
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        compose.setContent {
            ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {}, virtualScreenPreview = preview)
        }
        compose.waitForIdle()
        val before = compose.onNodeWithText("Message 29").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        val button = compose.onNodeWithContentDescription("Virtual screen preview")
        button.performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Virtual screen preview panel").assertIsDisplayed()
        val afterEnable = compose.onNodeWithText("Message 29").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(before, afterEnable)

        button.performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Virtual screen preview panel").assertDoesNotExist()
        val afterDisable = compose.onNodeWithText("Message 29").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(before, afterDisable)
    }
}
