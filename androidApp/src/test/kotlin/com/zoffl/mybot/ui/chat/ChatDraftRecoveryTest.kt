package com.zoffl.mybot.ui.chat

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureChat
import com.zoffl.mybot.fixtures.mockProjects
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.stateful.chat.ChatConversationData
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.mybot.stateful.speech.Dictation
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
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
class ChatDraftRecoveryTest {
    private val composeRule = createComposeRule()
    private val store = ViewModelStore()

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

    @After
    fun tearDown() {
        store.clear()
    }

    @Test
    fun restoresRejectedSubmittedDraftAfterStateRestoration() {
        val rejected = MutableSharedFlow<Pair<String, ChatPrompt>>(extraBufferCapacity = 4)
        val savedState = SavedStateHandle()
        val firstModel = createModel(savedState, rejected)
        store.put("first", firstModel)
        val restoration = StateRestorationTester(composeRule)
        var currentModel = firstModel

        restoration.setContent {
            val state by currentModel.state.collectAsState()
            MaterialTheme {
                ChatContent(state = state as ChatUiState.Conversation, chatModel = currentModel)
            }
        }

        composeRule.onNodeWithText("Message").performTextInput("Retry after rotate")
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Message").assertIsDisplayed()

        val restoredModel = createModel(savedState, rejected)
        store.put("restored", restoredModel)
        currentModel = restoredModel
        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        rejected.tryEmit(OPEN_CHAT_CWD to ChatPrompt("Retry after rotate", emptyList()))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Retry after rotate").assertIsDisplayed()
    }

    @Test
    fun ignoresLateRejectionAfterEditAndStateRestoration() {
        val rejected = MutableSharedFlow<Pair<String, ChatPrompt>>(extraBufferCapacity = 4)
        val savedState = SavedStateHandle()
        val firstModel = createModel(savedState, rejected)
        store.put("first", firstModel)
        val restoration = StateRestorationTester(composeRule)
        var currentModel = firstModel

        restoration.setContent {
            val state by currentModel.state.collectAsState()
            MaterialTheme {
                ChatContent(state = state as ChatUiState.Conversation, chatModel = currentModel)
            }
        }

        composeRule.onNodeWithText("Message").performTextInput("Original draft")
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Message").performTextInput(" ")
        composeRule.waitForIdle()

        val restoredModel = createModel(savedState, rejected)
        store.put("restored", restoredModel)
        currentModel = restoredModel
        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        rejected.tryEmit(OPEN_CHAT_CWD to ChatPrompt("Original draft", emptyList()))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Original draft").assertDoesNotExist()
    }

    private fun createModel(
        savedState: SavedStateHandle,
        rejected: MutableSharedFlow<Pair<String, ChatPrompt>>,
    ): ChatViewModel {
        val service = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = OPEN_CHAT_CWD))))
        val chatFlow = service.chat(OPEN_CHAT_CWD)
        val merged = MutableStateFlow(service.sessions.value.copy(sessions = mapOf(OPEN_CHAT_CWD to chatFlow.value)))
        val projects = mockProjects(merged).apply {
            every { rejectedPrompts } returns rejected
            coEvery { select(any()) } returns Result.Success(OPEN_CHAT_CWD)
            coEvery { send(any(), any()) } returns Result.Success(Unit)
        }
        val dictation = Dictation(mockk<SpeechGateway> {
            every { events } returns emptyFlow()
            coEvery { isAvailable() } returns Result.Success(false)
            coEvery { cancel() } returns Result.Success(Unit)
        }, service.permissions, AppDispatchers())
        return fixtureChat(
            savedState,
            OPEN_CHAT_CWD,
            merged,
            mockChatActions({}, null, {}),
            Result.Success(chatFlow),
            dictation,
            { Result.Failure("unused") },
            openingProjects = projects,
        )
    }
}
