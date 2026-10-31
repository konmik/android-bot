package com.zoffl.mybot

import com.zoffl.mybot.search.SearchPreferences

import com.zoffl.mybot.result.Result

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.TestApp as App
import com.zoffl.mybot.ui.AppState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BotChatTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun openingBotWithExistingMessagesAllowsContinuingTheConversation() {
        val bot = Project("calendar", "Calendar Confirmer", "calendar", "calendar-session")
        val sent = mutableListOf<String>()
        val selected = mutableListOf<String?>()
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready, sessionId = bot.sessionId, messages = listOf(
                    ChatMessage(ChatRole.User, "Check my calendar"),
                    ChatMessage(ChatRole.Assistant, "There is a meeting conflict."),
                )), projects = ProjectsState(listOf(bot)), providerCatalog = authenticatedModelCatalog(), deviceControlConnected = true, credentialStatus = storedScreenCredential())),
                onSend = sent::add,
                onSelectProject = onSelectProject@{
                    selected.add(it)
                    Result.Success(Unit)
                },
                onSendImages = { text, images ->
                    assertEquals(emptyList<ChatImage>(), images)
                    sent.add(text)
                    true
                },
            )
        }
        compose.onNodeWithText(bot.name).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("There is a meeting conflict.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Check my calendar").assertExists()
        compose.onNode(hasSetTextAction()).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("New").assertIsDisplayed()
        compose.onNodeWithContentDescription("Attach image").assertIsDisplayed().assertIsEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Which meetings conflict?")
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf(bot.id), selected)
            assertEquals(listOf("Which meetings conflict?"), sent)
        }
    }
}
