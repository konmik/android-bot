package com.zoffl.mybot

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatKeyboardBackgroundTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun openingKeyboardKeepsTheReservedSpacePaintedWithTheChatBackground() {
        lateinit var view: View
        var background = Color.Unspecified
        compose.setContent {
            view = LocalView.current
            background = if (isSystemInDarkTheme()) darkColorScheme().background else lightColorScheme().background
            Box(Modifier.fillMaxSize().background(Color.White)) {
                ChatTestScreen(ChatState(phase = ChatPhase.Ready), {})
            }
        }
        val editor = compose.onNode(hasSetTextAction())
        val initialBottom = editor.fetchSemanticsNode().boundsInRoot.bottom
        val imeHeight = 300
        compose.runOnIdle {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeHeight))
                .setVisible(WindowInsetsCompat.Type.ime(), true)
                .build()
            ViewCompat.dispatchApplyWindowInsets(view, insets)
        }
        compose.waitForIdle()
        assertTrue("Keyboard insets must move the composer above the reserved space",
            editor.fetchSemanticsNode().boundsInRoot.bottom < initialBottom - imeHeight / 2)
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        for (x in listOf(1, pixels.width / 2, pixels.width - 2)) {
            assertEquals("Keyboard space must keep the chat background", background, pixels[x, pixels.height - imeHeight / 2])
        }
    }
}
