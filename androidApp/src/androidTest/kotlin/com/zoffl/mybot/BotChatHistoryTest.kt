package com.zoffl.mybot

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.zoffl.mybot.chat.*
import com.zoffl.mybot.ui.chat.BotChatScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BotChatHistoryTest {
    @get:Rule val compose = createComposeRule()

    private fun run(index: Int) = ScheduledRun("run-$index", "Calendar", "/projects/calendar", "session-$index",
        "2026-10-26T10:0${index}:00Z", "completed", "2026-10-26 11:0${index}:00")
    private fun label(run: ScheduledRun) = "${run.startedLabel} - ${run.status}"
    private fun transcript(run: ScheduledRun) = TranscriptPage(listOf(
        ChatMessage(ChatRole.User, listOf(ChatContent.Text("Check calendar ${run.id}")), id = "${run.id}:prompt"),
        ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Saved result ${run.id}")), id = "${run.id}:reply"),
    ))
    private fun waitFor(text: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun choose(current: String, choice: String) {
        compose.onNodeWithText(current).performClick()
        compose.onAllNodesWithText(choice).onLast().performClick()
    }

    @Test
    fun emptyBotShowsActualRunAndSwitchingPreservesRegularDraft() {
        val run = run(1)
        val sent = mutableListOf<String>()
        var cleared = 0
        compose.setContent {
            BotChatScreen(ChatState(phase = ChatPhase.Ready, sessionId = "chat"), listOf(run), { selected, _ -> transcript(selected) },
                sent::add, projectName = "Calendar", sessionId = "chat", onClear = { cleared++ }, onSendImages = { text, images -> assertEquals(emptyList<ChatImage>(), images); sent.add(text); true })
        }
        waitFor("Saved result run-1")
        compose.onNodeWithText("Check calendar run-1").assertExists()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithText("New").assertDoesNotExist()
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
        compose.onNodeWithContentDescription("Attach image").assertDoesNotExist()
        choose(label(run), "Chat")
        compose.onNode(hasSetTextAction()).performTextInput("My regular draft")
        choose("Chat", label(run))
        waitFor("Saved result run-1")
        choose(label(run), "Chat")
        compose.onNode(hasSetTextAction()).assertTextEquals("My regular draft")
        compose.onNodeWithContentDescription("Send").performClick()
        compose.runOnIdle { assertEquals(listOf("My regular draft"), sent); assertEquals(0, cleared) }
    }

    @Test
    fun startupAndExistingRegularMessagesDoNotSelectARun() {
        val run = run(1)
        val state = mutableStateOf(ChatState(phase = ChatPhase.Starting, sessionId = "chat"))
        var reads = 0
        compose.setContent {
            BotChatScreen(state.value, listOf(run), { selected, _ -> reads++; transcript(selected) }, {}, projectName = "Calendar", sessionId = "chat")
        }
        compose.runOnIdle { assertEquals(0, reads) }
        compose.runOnIdle { state.value = ChatState(phase = ChatPhase.Ready, sessionId = "chat", messages = listOf(ChatMessage(ChatRole.User, "Regular question"))) }
        waitFor("Regular question")
        compose.runOnIdle { assertEquals(0, reads) }
        compose.onNode(hasSetTextAction()).assertExists()
        choose("Chat", label(run))
        waitFor("Saved result run-1")
        compose.runOnIdle { assertEquals(1, reads) }
    }

    @Test
    fun newRunsUpdateAutomaticSelectionButKeepExplicitSelection() {
        val first = run(1)
        val second = run(2)
        val third = run(3)
        val runs = mutableStateOf(listOf(first))
        compose.setContent {
            BotChatScreen(ChatState(phase = ChatPhase.Ready, sessionId = "chat"), runs.value, { selected, _ -> transcript(selected) }, {}, projectName = "Calendar", sessionId = "chat")
        }
        waitFor("Saved result run-1")
        compose.runOnIdle { runs.value = listOf(second, first) }
        waitFor("Saved result run-2")
        choose(label(second), label(first))
        waitFor("Saved result run-1")
        compose.runOnIdle { runs.value = listOf(third, second, first) }
        compose.onNodeWithText(label(first)).assertExists()
        compose.onNodeWithText("Saved result run-1").assertExists()
        choose(label(first), "Chat")
        compose.runOnIdle { runs.value = listOf(run(4), third, second, first) }
        compose.onNode(hasSetTextAction()).assertExists()
    }

    @Test
    fun failedTranscriptShowsItsErrorWithoutHistoricalActions() {
        compose.setContent {
            BotChatScreen(ChatState(phase = ChatPhase.Ready, sessionId = "chat"), listOf(run(1)), { _, _ -> error("Unsupported saved transcript version.") }, {}, projectName = "Calendar", sessionId = "chat")
        }
        waitFor("Unsupported saved transcript version.")
        compose.onNodeWithText("Unsupported saved transcript version.").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithText("New").assertDoesNotExist()
    }

    @Test
    fun lateReadCannotReplaceTheSelectedConversation() {
        val first = run(1)
        val second = run(2)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        compose.setContent {
            BotChatScreen(ChatState(phase = ChatPhase.Ready, sessionId = "chat"), listOf(first, second), { selected, _ ->
                if (selected.id == first.id) withContext(NonCancellable) { started.complete(Unit); release.await() }
                transcript(selected)
            }, {}, projectName = "Calendar", sessionId = "chat")
        }
        compose.waitUntil(10_000) { started.isCompleted }
        choose(label(first), label(second))
        waitFor("Saved result run-2")
        compose.runOnIdle { release.complete(Unit) }
        compose.waitForIdle()
        compose.onNodeWithText("Saved result run-2").assertExists()
        compose.onNodeWithText("Saved result run-1").assertDoesNotExist()
    }
}
