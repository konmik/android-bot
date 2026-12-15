package com.zoffl.mybot

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.ChatTestScreen as ChatScreen
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.device.VirtualScreenPreview
import com.zoffl.mybot.stateful.device.VirtualScreenPreviewState
import com.zoffl.mybot.ui.chat.computeVirtualScreenPreviewDp
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatVirtualScreenPreviewTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun buttonTogglesOneEighthScalePreviewPanelAndRendersStates() {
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
        compose.onNodeWithText("Virtual screen inactive").assertIsDisplayed()

        val metrics = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics
        val density = metrics.density
        val screenWidthDp = metrics.widthPixels / density
        val screenHeightDp = metrics.heightPixels / density
        val (expectedW, expectedH) = computeVirtualScreenPreviewDp(
            screenWidthDp = screenWidthDp,
            screenHeightDp = screenHeightDp,
            frameWidth = null,
            frameHeight = null,
            maxWidthDp = screenWidthDp,
            maxHeightDp = screenHeightDp,
        )
        val bounds = compose.onNodeWithContentDescription("Virtual screen preview panel").fetchSemanticsNode().boundsInRoot
        assertEquals(expectedW, bounds.width / density, 2f)
        assertEquals(expectedH, bounds.height / density, 2f)

        val jpeg = encodedSampleJpeg(180, 320)
        compose.runOnIdle {
            previewState.value = VirtualScreenPreviewState.Frame(180, 320, jpeg, 1L, 1L)
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Virtual screen preview frame").assertIsDisplayed()

        compose.runOnIdle {
            previewState.value = VirtualScreenPreviewState.Disconnected
        }
        compose.waitForIdle()
        compose.onNodeWithText("Device control disconnected").assertIsDisplayed()

        button.performClick()
        compose.waitForIdle()
        button.assertIsNotSelected()
        compose.onNodeWithContentDescription("Virtual screen preview panel").assertDoesNotExist()
    }

    private fun encodedSampleJpeg(width: Int, height: Int): String {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.rgb(40, 120, 220))
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 75, out)
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            bitmap.recycle()
        }
    }
}
