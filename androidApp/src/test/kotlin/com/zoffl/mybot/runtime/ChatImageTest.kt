package com.zoffl.mybot.runtime

import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.runtime.ChatContent
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.runtime.ChatRole
import com.zoffl.mybot.gateway.runtime.DecodedWireEvent
import com.zoffl.mybot.gateway.runtime.PiSessionEvent
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.gateway.runtime.encodeSessionCommand
import com.zoffl.mybot.gateway.runtime.toJsonObject
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatRow
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.chatPhaseOf
import com.zoffl.mybot.stateful.chat.conversationSubmission
import com.zoffl.mybot.stateful.chat.observe
import com.zoffl.mybot.stateful.chat.receive
import com.zoffl.mybot.stateful.chat.showIn
import com.zoffl.mybot.stateful.chat.toChatItems
import com.zoffl.mybot.util.UiText
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.stateful.chat.data

class ChatImageTest {
    private val image = ChatImage("/sessions/chat-1/attachments/photo.jpg", "image/jpeg")

    private fun event(json: String): PiSessionEvent = when (val decoded = decodeSessionEvent(json).assertSuccess()) {
        is DecodedWireEvent.Snapshot -> PiSessionEvent.Snapshot(decoded.snapshot, decoded.error)
        is DecodedWireEvent.Response -> PiSessionEvent.PromptReply(decoded.success, decoded.error)
        is DecodedWireEvent.Fatal -> PiSessionEvent.Fatal(decoded.error)
        DecodedWireEvent.Ignored -> error("Ignored event")
    }

    @Test
    fun imagePromptContainsFileReferenceWithoutImageBytes() {
        val command = encodeSessionCommand("image-1", "prompt", message = "", images = listOf(image)).toJsonObject()
        val attachment = command.getValue("images").jsonArray[0].jsonObject
        assertEquals("", command.getValue("message").jsonPrimitive.content)
        assertEquals(image.path, attachment.getValue("path").jsonPrimitive.content)
        assertEquals(image.mimeType, attachment.getValue("mimeType").jsonPrimitive.content)
        assertFalse(attachment.containsKey("data"))
    }

    @Test
    fun imageReferencesSurviveSnapshotHistoryAndImageOnlyRows() {
        val message = """{"id":"photo","role":"user","content":[{"type":"image","path":"${image.path}","mimeType":"${image.mimeType}"}]}"""
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[$message]}}"""))
        assertEquals(listOf(ChatContent.Image(image)), state.data.messages.single().content)
        assertEquals(listOf(ChatRow.Image(ChatRole.User, image)), state.data.messages.toChatItems().map { it.row })
        val expanded = state.receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"earlier","role":"user","content":"Earlier"},$message]}}"""))
        assertEquals(state.data.messages.toChatItems().single(), expanded.data.messages.toChatItems().last())
        assertEquals(image, (expanded.data.messages.toChatItems().map { it.row }.last() as ChatRow.Image).image)
    }

    @Test
    fun rejectedImagePromptRestoresReadyStateForRetry() {
        val prompt = ChatPrompt("", listOf(image))
        val initial = ChatState.Ready()
        var turn = conversationSubmission("image-1", initial, prompt)
        val pending = turn.showIn(initial)
        assertEquals(listOf(ChatRow.Image(ChatRole.User, image)), pending.data.messages.toChatItems().map { it.row })
        val observation = turn.observe(pending, event("""{"id":"image-1","type":"response","command":"prompt","success":false,"error":"Image file missing"}""")).also { turn = it.submission }
        val state = observation.chat
        assertEquals(emptyList<ChatRow>(), state.data.messages.toChatItems().map { it.row })
        assertEquals(ChatPhase.Ready, chatPhaseOf(state))
        assertEquals(UiText.Literal("Image file missing"), state.data.error)
        assertTrue(observation.rejected)
        assertEquals(true, turn.complete)
    }
}
