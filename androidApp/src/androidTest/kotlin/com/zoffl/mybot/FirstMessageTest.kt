package com.zoffl.mybot

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.ui.chat.ChatScreen
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class FirstMessageTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun firstMessageAppearsBeforeReceivingAnyReply(): Unit = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val session = ConversationSession(application, sessionId = UUID.randomUUID().toString())
        try {
            val ready = withTimeout(60_000) { session.state.first { it.phase != ChatPhase.Starting } }
            assertEquals(ready.error, ChatPhase.Ready, ready.phase)
            val shown = mutableStateOf(ready)
            compose.setContent {
                ChatScreen(shown.value, onSend = { prompt ->
                    assertTrue(session.send(prompt))
                    shown.value = session.state.value
                })
            }
            compose.onNode(hasSetTextAction()).performTextInput("First message before reply")
            compose.onNodeWithContentDescription("Send").performClick()
            compose.onNodeWithText("First message before reply").assertIsDisplayed()
        } finally {
            session.close()
        }
    }
}
