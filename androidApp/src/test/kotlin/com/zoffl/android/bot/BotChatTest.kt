package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import com.zoffl.android.bot.stateful.search.SearchPreferences

import com.zoffl.android.bot.util.Result

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.projectCwd
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.TestApp as App
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class BotChatTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun openingBotWithExistingMessagesAllowsContinuingTheConversation() {
        val bot = Project("Calendar Confirmer", "calendar")
        val sent = mutableListOf<String>()
        val selected = mutableListOf<String?>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(ChatConversationData(cwd = projectCwd(bot), messages = listOf(
                    ChatMessage(ChatRole.User, "Check my calendar"),
                    ChatMessage(ChatRole.Assistant, "There is a meeting conflict."),
                ))), projects = ProjectsState(listOf(bot)), providers = fixtureProvider(authenticatedModelCatalog()), device = fixtureDevice(true), credentialStatus = storedScreenCredential())),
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
        compose.onNodeWithText("New").assertDoesNotExist()
        compose.onNodeWithContentDescription("Attach image").assertIsDisplayed().assertIsEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Which meetings conflict?")
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf(bot.folder), selected)
            assertEquals(listOf("Which meetings conflict?"), sent)
        }
    }
}
