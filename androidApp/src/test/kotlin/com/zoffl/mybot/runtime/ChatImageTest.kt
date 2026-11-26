package com.zoffl.mybot.runtime

import com.zoffl.mybot.stateful.chat.toChatItems
import com.zoffl.mybot.stateful.chat.showIn
import com.zoffl.mybot.stateful.chat.observe
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatRow
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.util.appJson
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.gateway.runtime.promptCommand
import com.zoffl.mybot.stateful.chat.receive
import com.zoffl.mybot.stateful.chat.conversationSubmission

class ChatImageTest {
    private val image = ChatImage("/sessions/chat-1/attachments/photo.jpg", "image/jpeg")

    @Test
    fun imagePromptContainsFileReferenceWithoutImageBytes() {
        val command = appJson.parseToJsonElement(appJson.encodeToString(promptCommand("image-1", "", listOf(image)))).jsonObject
        val attachment = command.getValue("images").jsonArray[0].jsonObject
        assertEquals("", command.getValue("message").jsonPrimitive.content)
        assertEquals(image.path, attachment.getValue("path").jsonPrimitive.content)
        assertEquals(image.mimeType, attachment.getValue("mimeType").jsonPrimitive.content)
        assertFalse(attachment.containsKey("data"))
    }

    @Test
    fun imageReferencesSurviveSnapshotHistoryAndImageOnlyRows() {
        val message = """{"id":"photo","role":"user","content":[{"type":"image","path":"${image.path}","mimeType":"${image.mimeType}"}]}"""
        val state = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[$message]}}""").assertSuccess())
        assertEquals(listOf(ChatContent.Image(image)), state.messages.single().content)
        assertEquals(listOf(ChatRow.Image(ChatRole.User, image)), state.messages.toChatItems().map { it.row })
        val expanded = state.receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"earlier","role":"user","content":"Earlier"},$message]}}""").assertSuccess())
        assertEquals(state.messages.toChatItems().single(), expanded.messages.toChatItems().last())
        assertEquals(image, (expanded.messages.toChatItems().map { it.row }.last() as ChatRow.Image).image)
    }

    @Test
    fun rejectedImagePromptRestoresReadyStateForRetry() {
        val prompt = ChatPrompt("", listOf(image))
        val initial = ChatState(phase = ChatPhase.Ready)
        var turn = conversationSubmission("image-1", initial, prompt)
        val pending = turn.showIn(initial)
        assertEquals(listOf(ChatRow.Image(ChatRole.User, image)), pending.messages.toChatItems().map { it.row })
        val state = turn.observe(pending, decodeSessionEvent("""{"id":"image-1","type":"response","command":"prompt","success":false,"error":"Image file missing"}""").assertSuccess()).also { turn = it.submission }.chat
        assertEquals(emptyList<ChatRow>(), state.messages.toChatItems().map { it.row })
        assertEquals(ChatPhase.Ready, state.phase)
        assertEquals("Image file missing", state.error)
        assertEquals(prompt, state.rejectedPrompt)
        assertEquals(true, turn.complete)
    }
}
