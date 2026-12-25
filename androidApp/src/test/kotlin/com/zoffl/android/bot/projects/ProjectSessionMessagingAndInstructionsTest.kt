package com.zoffl.android.bot.projects

import android.app.Application
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.projects.SessionAvailability
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSessionMessagingAndInstructionsTest {
    @Test
    fun startupQueuesOneImagePromptAndSendsItWhenHistoryIsReady() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler, finishStartupAutomatically = false, cwd = "/projects/notes/chats")
        val session = fixture.session
        val image = ChatImage("photo.png", "image/png")
        try {
            assertEquals("Enter a message or attach an image.", session.send(ChatPrompt("", emptyList())).assertFailure())
            session.send(ChatPrompt("", listOf(image))).assertSuccess()
            assertTrue(session.state.value.pending)
            assertEquals(listOf(ChatContent.Image(image)), session.state.value.chat.data.messages.single().content)
            assertEquals("The conversation has queued work.", session.send(ChatPrompt("Another prompt", emptyList())).assertFailure())
            assertFalse("prompt" in fixture.commands)

            runCurrent()
            fixture.ready()
            runCurrent()
            assertFalse(session.state.value.pending)
            assertEquals(listOf(image.path), fixture.requests.single { it.getValue("type").jsonPrimitive.content == "prompt" }["images"]!!.jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content })
            assertEquals(listOf(ChatContent.Image(image)), session.state.value.chat.data.messages.single().content)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun startupFailureRestoresTheQueuedDraft() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        val draft = ChatPrompt("Unsent after startup", emptyList())
        val rejected = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { session.rejectedPrompts.collect(rejected::add) }
        try {
            session.send(draft).assertSuccess()
            runCurrent()
            fixture.fail("Startup failed")
            runCurrent()
            assertEquals(ChatPhase.Failed, chatPhaseOf(session.state.value.chat))
            assertEquals(UiText.Literal("Startup failed"), session.state.value.chat.data.error)
            assertEquals(draft, rejected.lastOrNull())
            assertTrue(session.state.value.chat.data.messages.isEmpty())
            assertFalse(session.state.value.pending)
        } finally {
            collector.cancel()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun aQueuedPromptThatCannotReachTheWorkerReturnsToTheDraft() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler, finishStartupAutomatically = false)
        fixture.failedCommand = "prompt"
        val session = fixture.session
        val draft = ChatPrompt("Unsent after write error", emptyList())
        val rejected = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { session.rejectedPrompts.collect(rejected::add) }
        try {
            session.send(draft).assertSuccess()
            runCurrent()
            fixture.ready()
            runCurrent()
            assertEquals(UiText.Literal("Could not send prompt"), session.state.value.chat.data.error)
            assertEquals(draft, rejected.lastOrNull())
            assertFalse(session.state.value.pending)
        } finally {
            collector.cancel()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun unloadingBeforeStartupRestoresTheDraftAndRemovesItsPendingMessage() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        val draft = ChatPrompt("Keep this draft", emptyList())
        val rejected = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { session.rejectedPrompts.collect(rejected::add) }
        try {
            session.send(draft).assertSuccess()
            session.unload().assertSuccess()
            runCurrent()
            assertEquals(draft, rejected.lastOrNull())
            assertTrue(session.state.value.chat.data.messages.isEmpty())
            assertFalse(session.state.value.loaded)
            assertFalse(session.state.value.pending)
        } finally {
            collector.cancel()
            session.retire().assertSuccess()
        }
    }

    @Test
    fun historyRequestsWaitForStartupAndClearRemovesHistory() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler, finishStartupAutomatically = false)
        val session = fixture.session
        try {
            session.steer(ChatPrompt("Not running", emptyList())).assertFailure()
            session.stop().assertFailure()
            val loading = backgroundScope.async { session.loadOlder() }
            runCurrent()
            assertTrue(session.state.value.chat.data.loadingHistory)
            assertFalse("load_history" in fixture.commands)

            val recent = fixture.textMessage("assistant", "Recent", "recent")
            val older = fixture.textMessage("assistant", "Older", "older")
            fixture.ready(fixture.snapshot(messages = listOf(recent), historyCursor = "recent", hasOlderMessages = true))
            loading.await().assertSuccess()
            assertEquals("recent", fixture.requests.single { it.getValue("type").jsonPrimitive.content == "load_history" }.getValue("before").jsonPrimitive.content)
            fixture.ready(fixture.snapshot(messages = listOf(older, recent)))
            fixture.reply("load_history")
            runCurrent()
            assertEquals(listOf("Older", "Recent"), session.state.value.chat.data.messages.map(::chatMessageText))
            assertFalse(session.state.value.chat.data.loadingHistory)

            session.clear().assertSuccess()
            assertTrue(session.state.value.chat.data.messages.isEmpty())
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun anUnansweredClearDoesNotBlockRevokingTheSession() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler)
        val session = fixture.session
        fixture.holdClearReply = true
        val clearing = backgroundScope.async { session.clear() }
        try {
            runCurrent()
            assertTrue("clear" in fixture.commands)
            assertFalse(clearing.isCompleted)

            val revoking = backgroundScope.async { session.markDeleting() }
            runCurrent()
            assertTrue(revoking.isCompleted)
            assertEquals(SessionAvailability.Deleting, session.state.value.availability)
            session.unload().assertSuccess()
            clearing.await().assertFailure()
        } finally {
            if (!clearing.isCompleted && "clear" in fixture.commands) {
                fixture.ready()
                fixture.reply("clear")
            }
            session.retire().assertSuccess()
        }
    }

    @Test
    fun scheduledWorkUsesVirtualDisplayAndReusesItsCompletedResult() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler, origin = ConversationOrigin.OpenChat)
        val session = fixture.session
        try {
            session.open().assertSuccess()
            runCurrent()
            val scheduled = backgroundScope.async { session.runScheduledTurn("Scheduled") }
            runCurrent()
            assertEquals(listOf(DisplayPolicy.PhysicalAllowed, DisplayPolicy.VirtualOnly), fixture.policies)
            assertEquals("A scheduled turn is running.", session.loadOlder().assertFailure())

            val question = fixture.textMessage("user", "Scheduled", "prompt")
            val answer = fixture.textMessage("assistant", "Result", "answer")
            fixture.event(fixture.snapshot(messages = listOf(question, answer)))
            assertEquals("Result", scheduled.await().assertSuccess())
            assertEquals(1, fixture.commands.count { it == "prompt" })
            assertFalse(session.state.value.loaded)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun anIdleConversationReleasesItsWorkerAndCanReceiveAnotherPrompt() = runTest {
        val fixture = ProjectSessionTestFixture(testScheduler)
        val session = fixture.session
        try {
            session.open().assertSuccess()
            runCurrent()
            advanceTimeBy(600_000)
            runCurrent()
            assertFalse(session.state.value.loaded)
            session.send(ChatPrompt("Open again", emptyList())).assertSuccess()
            runCurrent()
            assertEquals(2, fixture.policies.size)
            assertEquals("Open again", fixture.requests.single { it.getValue("type").jsonPrimitive.content == "prompt" }.getValue("message").jsonPrimitive.content)
        } finally {
            session.retire().assertSuccess()
        }
    }

    @Test
    fun botInstructionsLoadOnConfirmedEmptyHistoryAndClearWhenMessagesArrive() = runTest {
        val store = mockk<ProjectStore> {
            coEvery { readInstructions(any()) } returnsMany listOf(Result.Success("# Bot instructions"), Result.Success("  "))
        }
        val fixture = ProjectSessionTestFixture(testScheduler, finishStartupAutomatically = false, origin = ConversationOrigin.Bot, cwd = "/projects/first", store = store)
        try {
            fixture.session.open().assertSuccess()
            runCurrent()
            assertNull(fixture.session.state.value.botInstructions)
            coVerify(exactly = 0) { store.readInstructions(any()) }

            fixture.ready()
            runCurrent()
            assertEquals("# Bot instructions", fixture.session.state.value.botInstructions)
            coVerify(exactly = 1) { store.readInstructions(any()) }

            fixture.ready(fixture.snapshot(modelName = "Changed model"))
            runCurrent()
            assertEquals("# Bot instructions", fixture.session.state.value.botInstructions)
            coVerify(exactly = 1) { store.readInstructions(any()) }

            fixture.ready(fixture.snapshot(messages = listOf(fixture.textMessage("assistant", "Reply"))))
            runCurrent()
            assertNull(fixture.session.state.value.botInstructions)

            fixture.ready(fixture.snapshot(historyCursor = "rev-1"))
            runCurrent()
            assertNull(fixture.session.state.value.botInstructions)
            coVerify(exactly = 2) { store.readInstructions(any()) }
        } finally {
            fixture.session.retire().assertSuccess()
            runCurrent()
        }
    }

    @Test
    fun replacesAnInstructionsReadWhenTheSameBotHasNewlyEmptyHistory() = runTest {
        val firstRead = CompletableDeferred<Result<String?, String>>()
        val secondRead = CompletableDeferred<Result<String?, String>>()
        var nextRead = firstRead
        val store = mockk<ProjectStore> {
            coEvery { readInstructions(any()) } coAnswers {
                val read = nextRead
                nextRead = secondRead
                withContext(NonCancellable) { read.await() }
            }
        }
        val fixture = ProjectSessionTestFixture(testScheduler, finishStartupAutomatically = false, origin = ConversationOrigin.Bot, cwd = "/projects/first", store = store)
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            runCurrent()
            assertFalse(fixture.session.state.value.botInstructionsLoaded)

            fixture.ready(fixture.snapshot(historyCursor = "rev-2"))
            runCurrent()
            firstRead.complete(Result.Success("Old instructions"))
            runCurrent()

            assertNull(fixture.session.state.value.botInstructions)
            assertFalse(fixture.session.state.value.botInstructionsLoaded)
            coVerify(exactly = 2) { store.readInstructions(any()) }
            secondRead.complete(Result.Failure("Could not read instructions"))
            runCurrent()
            assertNull(fixture.session.state.value.botInstructions)
            assertTrue(fixture.session.state.value.botInstructionsLoaded)
        } finally {
            firstRead.complete(Result.Success(null))
            secondRead.complete(Result.Success(null))
            fixture.session.retire().assertSuccess()
            runCurrent()
        }
    }
}
