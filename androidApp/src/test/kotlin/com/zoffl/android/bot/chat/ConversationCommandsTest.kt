package com.zoffl.android.bot.chat

import android.app.Application
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConversationCommandsTest {
    @Test fun stopFollowsThePromptAndUsesTheIdleSnapshotEvenBeforeNativeAcceptance() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.sendText("Original instruction").assertSuccess()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            assertTrue((transport.session.state.value.chat as? ChatState.Responding)?.stopping == true)
            transport.session.sendText("A conflicting prompt").assertFailure()
            transport.session.steerText("A conflicting steer").assertFailure()
            transport.session.stop().assertFailure()
            runCurrent()
            assertEquals(listOf("prompt", "abort"), transport.commands().takeLast(2).map { it.stringValue("type") })
            val stop = transport.commands().last()
            transport.publish(transport.snapshot(messages = listOf(
                transport.textMessage("user", "Original instruction", "native-user"),
            )))
            runCurrent()
            assertFalse(stopping.isCompleted)
            transport.acknowledge(stop)
            runCurrent()
            stopping.await().assertSuccess()
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
            assertTrue(transport.session.state.value.chat is ChatState.Ready)
            assertEquals(listOf("Original instruction"), transport.session.state.value.chat.data.messages.map(::chatMessageText))
            transport.session.sendText("Continue in the same conversation").assertSuccess()
        } finally { transport.session.retire() }
    }

    @Test fun clearWaitsForItsMatchingReplyAndClearsOnlyAuthoritativeHistory() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.busy()
            runCurrent()
            transport.session.clear().assertFailure()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            val stop = transport.commands().last()
            val saved = transport.textMessage("user", "Saved message", "saved")
            transport.publish(transport.snapshot(messages = listOf(saved)))
            transport.acknowledge(stop)
            runCurrent()
            stopping.await().assertSuccess()
            val clearing = async(start = CoroutineStart.UNDISPATCHED) { transport.session.clear() }
            assertEquals(listOf("Saved message"), transport.session.state.value.chat.data.messages.map(::chatMessageText))
            transport.session.sendText("A conflicting prompt").assertFailure()
            runCurrent()
            val clear = transport.commands().last()
            transport.acknowledge("another-request", clear.stringValue("type"))
            runCurrent()
            assertFalse(clearing.isCompleted)
            assertEquals(listOf("Saved message"), transport.session.state.value.chat.data.messages.map(::chatMessageText))
            transport.publish(transport.snapshot())
            runCurrent()
            assertFalse(clearing.isCompleted)
            assertTrue(transport.session.state.value.chat.data.messages.isEmpty())
            transport.acknowledge(clear)
            runCurrent()
            clearing.await().assertSuccess()
            assertTrue(transport.session.state.value.chat.data.messages.isEmpty())
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
            assertFalse(transport.session.state.value.chat.data.hasOlderMessages)
            transport.session.sendText("A fresh context in the same session").assertSuccess()
        } finally { transport.session.retire() }
    }

    @Test fun failedControlsPreserveHistoryAndReleaseAdmission() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            transport.busy()
            runCurrent()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            val command = transport.commands().last()
            transport.events.send(Result.Success(transport.response(command.stringValue("id"), "abort", false, "Stop rejected")))
            runCurrent()
            stopping.await().assertFailure()
            assertEquals(ChatPhase.Responding, chatPhaseOf(transport.session.state.value.chat))
            assertEquals(listOf("Original instruction"), transport.session.state.value.chat.data.messages.map(::chatMessageText))
            assertFalse((transport.session.state.value.chat as ChatState.Responding).stopping)
            assertEquals(UiText.Literal("Stop rejected"), transport.session.state.value.chat.data.error)
        } finally { transport.session.retire() }
    }

    @Test fun stoppingPreservesAPromptRejectedBeforeTheAbortReply() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        val rejected = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { transport.session.rejectedPrompts.collect(rejected::add) }
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.sendText("Recover this prompt").assertSuccess()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            val prompt = transport.commands().single { it.stringValue("type") == "prompt" }
            val stop = transport.commands().single { it.stringValue("type") == "abort" }
            transport.events.send(Result.Success(transport.response(prompt.stringValue("id"), "prompt", false, "Prompt rejected")))
            transport.publish(transport.snapshot())
            transport.acknowledge(stop)
            runCurrent()
            stopping.await().assertSuccess()
            assertEquals("Recover this prompt", rejected.lastOrNull()?.text)
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
        } finally { collector.cancel(); transport.session.retire() }
    }

    @Test fun cancellingAControlWaiterDoesNotCancelItsSessionOwnedTimeout() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            transport.busy()
            runCurrent()
            val stopping = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            stopping.cancelAndJoin()
            advanceTimeBy(60_001)
            runCurrent()
            assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
            assertTrue(transport.session.state.value.chat is ChatState.Failed)
            assertEquals(UiText.Literal("The chat control request timed out."), transport.session.state.value.chat.data.error)
        } finally { transport.session.retire() }
    }

    @Test fun steeringRequiresNativeBusyStateAndTracksAcknowledgementsById() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        try {
            transport.session.open().assertSuccess()
            transport.session.steerText("Wait for startup").assertFailure()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.steerText("Not busy").assertFailure()
            transport.session.sendText("Original instruction").assertSuccess()
            transport.session.steerText("Wait for the native run").assertFailure()
            runCurrent()
            val original = transport.commands().single { it.stringValue("type") == "prompt" }
            transport.events.send(Result.Success(transport.response(original.stringValue("id"), "prompt", true)))
            transport.busy()
            runCurrent()
            transport.session.steerText(" ").assertFailure()
            val image = ChatImage("/workspace/photo.png", "image/png")
            val before = transport.session.state.value.chat.data.messages
            transport.session.steerText("  Follow this instead  ", listOf(image)).assertSuccess()
            transport.session.steerText("Do not overwrite pending steering").assertFailure()
            runCurrent()
            val steering = transport.commands().single { it.stringValue("type") == "steer" }
            assertEquals("  Follow this instead  ", steering.stringValue("message"))
            assertEquals(image.path, steering["images"]!!.jsonArray.single().jsonObject.stringValue("path"))
            assertEquals(image.mimeType, steering["images"]!!.jsonArray.single().jsonObject.stringValue("mimeType"))
            assertEquals(before, transport.session.state.value.chat.data.messages)
            transport.events.send(Result.Success(transport.response("unrelated", "steer", true)))
            runCurrent()
            transport.session.steerText("Still awaiting acknowledgement").assertFailure()
            transport.events.send(Result.Success(transport.response(steering.stringValue("id"), "steer", true)))
            runCurrent()
            assertEquals(ChatPhase.Responding, chatPhaseOf(transport.session.state.value.chat))
            transport.session.steerText("Another instruction").assertSuccess()
        } finally { transport.session.retire() }
    }

    @Test fun rejectedSteeringRecoversItsDraftWithoutReplacingTheActiveTurn() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        val rejectedPrompts = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { transport.session.rejectedPrompts.collect(rejectedPrompts::add) }
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.sendText("Original instruction").assertSuccess()
            runCurrent()
            val original = transport.commands().single { it.stringValue("type") == "prompt" }
            transport.events.send(Result.Success(transport.response(original.stringValue("id"), "prompt", true)))
            transport.busy()
            runCurrent()
            transport.session.steerText("Recover this instruction").assertSuccess()
            runCurrent()
            val steering = transport.commands().single { it.stringValue("type") == "steer" }
            transport.events.send(Result.Success(transport.response(steering.stringValue("id"), "steer", false, "Steering rejected")))
            runCurrent()
            val rejected = transport.session.state.value.chat
            assertEquals("Recover this instruction", rejectedPrompts.lastOrNull()?.text)
            assertEquals(UiText.Literal("Steering rejected"), rejected.data.error)
            assertEquals(ChatPhase.Responding, chatPhaseOf(rejected))
            assertTrue(rejected.data.agentBusy)
            assertEquals(listOf("Original instruction"), rejected.data.messages.map(::chatMessageText))
            transport.publish(transport.snapshot(messages = listOf(
                transport.textMessage("user", "Original instruction", "original-user"),
                transport.textMessage("assistant", "Original answer", "original-answer"),
            )))
            runCurrent()
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
            assertEquals(listOf("Original instruction", "Original answer"), transport.session.state.value.chat.data.messages.map(::chatMessageText))
            transport.session.sendText("The next turn").assertSuccess()
        } finally { collector.cancel(); transport.session.retire() }
    }

    @Test fun pendingSteeringSurvivesWriteFailureSessionFailureAndClose() = runTest {
        for (failure in listOf("write", "fatal", "close")) {
            val transport = ConversationCommandsFixture(testScheduler)
            val rejected = mutableListOf<ChatPrompt>()
            val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { transport.session.rejectedPrompts.collect(rejected::add) }
            try {
                transport.session.open().assertSuccess()
                runCurrent()
                transport.ready()
                transport.busy()
                runCurrent()
                transport.failDelivery = failure == "write"
                transport.session.steerText("Keep this steering draft").assertSuccess()
                when (failure) {
                    "fatal" -> transport.events.send(Result.Failure("Agent stopped"))
                    "close" -> transport.session.unload().assertSuccess()
                }
                runCurrent()
                assertEquals("Keep this steering draft", rejected.lastOrNull()?.text)
                transport.session.steerText("After failure").assertFailure()
                if (failure != "close") assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
            } finally { collector.cancel(); transport.session.retire() }
        }
    }
}
