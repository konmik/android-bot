package com.zoffl.android.bot.chat

import com.zoffl.android.bot.stateful.chat.toChatItems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatRow
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.ChatTool
import com.zoffl.android.bot.stateful.chat.ChatToolStatus

class ChatPresentationTest {
    @Test
    fun captionsStayOnTheCorrectSideOfEachImage() {
        val first = ChatImage("/photos/first.png", "image/png")
        val second = ChatImage("/photos/second.jpg", "image/jpeg")
        val state = ChatState.Ready(ChatConversationData(messages = listOf(
            ChatMessage(ChatRole.Assistant, listOf(
                ChatContent.Text("First photo"), ChatContent.Image(first),
                ChatContent.Text("Second photo"), ChatContent.Image(second), ChatContent.Text("Finished"),
            )),
        )))

        assertEquals(listOf(
            ChatRow.Message(ChatRole.Assistant, "First photo"), ChatRow.Image(ChatRole.Assistant, first),
            ChatRow.Message(ChatRole.Assistant, "Second photo"), ChatRow.Image(ChatRole.Assistant, second),
            ChatRow.Message(ChatRole.Assistant, "Finished"),
        ), state.data.messages.toChatItems().map { it.row })
    }

    @Test
    fun streamedTextAndLoadedHistoryDoNotChangeTheIdentityOfExistingRows() {
        val image = ChatImage("/photo.png", "image/png")
        val answer = ChatMessage(ChatRole.Assistant,
            listOf(ChatContent.Text("Partial"), ChatContent.Image(image)), id = "answer")
        val initial = ChatState.Ready(ChatConversationData(messages = listOf(answer))).data.messages.toChatItems()
        val completed = answer.copy(content = listOf(ChatContent.Text("Complete answer"), ChatContent.Image(image)))
        val updated = ChatState.Ready(ChatConversationData(messages = listOf(completed))).data.messages.toChatItems()
        val older = ChatMessage(ChatRole.User, listOf(ChatContent.Text("Earlier question")), id = "earlier")
        val expanded = ChatState.Ready(ChatConversationData(messages = listOf(older, completed))).data.messages.toChatItems()

        assertEquals(2, initial.size)
        assertEquals(initial.map { it.key }, updated.map { it.key })
        assertEquals(ChatRow.Message(ChatRole.Assistant, "Complete answer"), updated.first().row)
        assertEquals(updated, expanded.takeLast(2))
        assertEquals(expanded.size, expanded.map { it.key }.distinct().size)
    }

    @Test
    fun toolResultsAndReplayedCallsAppearOnceWithTheirOutput() {
        val image = ChatImage("/photo.png", "image/png")
        val state = ChatState.Ready(ChatConversationData(messages = listOf(
            ChatMessage(ChatRole.Assistant, listOf(ChatContent.ToolCall("read"), ChatContent.Image(image),
                ChatContent.ToolCall("read"), ChatContent.ToolCall("search"))),
            ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("private file contents")), toolCallId = "read"),
            ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("private search results")), toolCallId = "search"),
            ChatMessage(ChatRole.Assistant, "Done"),
        )))

        assertEquals(listOf(ChatRow.Tools(listOf(ChatTool("read", "", "", "private file contents", status = ChatToolStatus.Complete))),
            ChatRow.Image(ChatRole.Assistant, image),
            ChatRow.Tools(listOf(ChatTool("search", "", "", "private search results", status = ChatToolStatus.Complete))),
            ChatRow.Message(ChatRole.Assistant, "Done")), state.data.messages.toChatItems().map { it.row })
    }

    @Test
    fun resultsWithoutCallIdsRemainVisible() {
        val state = ChatState.Ready(ChatConversationData(messages = listOf(
            ChatMessage(ChatRole.Tool, "first private result"), ChatMessage(ChatRole.Tool, "second private result"),
        )))

        val tools = (state.data.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools
        assertEquals(listOf("first private result", "second private result"), tools.map { it.output })
        assertTrue(tools.all { it.status == ChatToolStatus.Complete })
        assertEquals(2, tools.map { it.id }.distinct().size)
    }

    @Test
    fun emptyAssistantUpdatesDoNotCreateBlankBubbles() {
        val state = ChatState.Ready(ChatConversationData(messages = listOf(
            ChatMessage(ChatRole.Assistant, emptyList()), ChatMessage(ChatRole.Assistant, " \n "),
        )))

        assertTrue(state.data.messages.toChatItems().map { it.row }.isEmpty())
    }
}
