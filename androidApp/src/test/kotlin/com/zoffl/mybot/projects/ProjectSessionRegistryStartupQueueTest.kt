package com.zoffl.mybot.projects

import io.mockk.every

import kotlinx.serialization.json.jsonObject

import kotlinx.serialization.json.JsonObject

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.fixtures.conversationSession

import android.content.Context

import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import io.mockk.*
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import java.util.concurrent.CountDownLatch
import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionMessage
import com.zoffl.mybot.gateway.runtime.SessionContent
import kotlinx.coroutines.test.advanceTimeBy
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.stateful.schedule.PromptDispatch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectManager
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.SessionLocation

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSessionRegistryStartupQueueTest {
    @Test
    fun aRemovedContextCannotReopenOrChangeItsReplacement() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            val id = requireNotNull(fixture.sessions.state.value.chat.sessionId)
            val removed = fixture.registry.context(id).assertSuccess()
            fixture.registry.remove(setOf(id))
            val replacement = fixture.registry.resolve(SessionLocation(id, null, "/workspace", ConversationOrigin.OpenChat)).assertSuccess()
            replacement.fail("Replacement remains available")
            removed.fail("Stale failure")
            removed.markDeleting()
            removed.restore()
            removed.open().assertFailure()
            assertFalse(removed.send("Stale prompt", emptyList()))
            removed.loadOlder()
            removed.acquireScheduled(requireNotNull(backgroundScope.coroutineContext[Job])).assertFailure()
            assertFalse(removed.prepareBackup())
            runCurrent()
            assertTrue(fixture.transports.isEmpty())
            assertSame(replacement, fixture.registry.context(id).assertSuccess())
            assertEquals("Replacement remains available", fixture.sessions.state.value.chat.error)
            assertEquals(null, removed.state.value.chat.error)
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun backupBlocksContextWorkAndReleasesAnImageOnlySubmissionWithItsOriginalAttachments() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            val id = requireNotNull(fixture.sessions.state.value.chat.sessionId)
            val context = fixture.registry.context(id).assertSuccess()
            assertTrue(context.prepareBackup())
            assertFalse(context.send("During backup", emptyList()))
            context.loadOlder()
            context.acquireScheduled(requireNotNull(backgroundScope.coroutineContext[Job])).assertFailure()
            runCurrent()
            assertTrue(fixture.transports.isEmpty())
            context.finishBackup()
            assertFalse(context.send(" ", emptyList()))
            assertTrue(fixture.transports.isEmpty())
            val image = ChatImage("/sessions/$id/attachments/photo.png", "image/png")
            val images = mutableListOf(image)
            assertTrue(context.send("", images))
            images.clear()
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready()
            runCurrent()
            val prompt = connection.commands().single { it.type == "prompt" }
            assertEquals("", prompt.message)
            assertEquals(listOf(image.path), prompt.images.map { it.path })
            assertEquals(ChatPhase.Responding, context.state.value.chat.phase)
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun cancellingRemovalStillRetiresTheContextBeforeMembershipDisappears() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val fixture = Fixture(testScheduler, beforeSession = { entered.complete(Unit); release.await() })
        try {
            runCurrent()
            val id = fixture.sessions.state.value.chat.sessionId!!
            val context = fixture.registry.context(id).assertSuccess()
            val opening = backgroundScope.async(Dispatchers.Default) { context.open() }
            entered.await()
            val removing = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { fixture.registry.remove(setOf(id)) }
            removing.cancel()
            assertSame(context, fixture.registry.context(id).assertSuccess())
            release.countDown()
            assertTrue(opening.await() is Result.Success)
            removing.join()
            fixture.registry.context(id).assertFailure()
            assertFalse(context.send("Retired context", emptyList()))
            assertFalse(id in fixture.registry.state.value.ids)
        } finally { release.countDown(); fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun failedDeletionKeepsObservingTheLoadedConversation() = runTest {
        val fixture = Fixture(testScheduler)
        val removal = CompletableDeferred<Result<Unit, String>>()
        try {
            runCurrent()
            val project = fixture.repository.create("Project", "project").assertSuccess()
            fixture.sessions.select(project.id).assertSuccess()
            runCurrent()
            val connection = fixture.transports.single()
            val deletion = backgroundScope.async {
                ProjectManager(fixture.sessions, fixture.repository, mockk<ScheduleTasks> { coEvery { this@mockk.deleteForDirectory(any()) } coAnswers {
                removal.await()
            } }).delete(project.id)
            }
            runCurrent()
            connection.ready()
            runCurrent()
            removal.complete(Result.Failure("Schedule removal failed"))
            deletion.await().assertFailure()
            assertEquals(ChatPhase.Ready, fixture.sessions.state.value.chat.phase)
            assertFalse(connection.closed)
            assertTrue(fixture.sessions.send("Still available"))
        } finally { removal.complete(Result.Failure("Stopped")); fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun failedRecordRemovalRestoresTheSameContextForRetry() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            fixture.sessions.select(null).assertSuccess()
            runCurrent()
            fixture.transports.single().ready()
            runCurrent()
            val id = fixture.sessions.state.value.chat.sessionId!!
            val context = fixture.registry.context(id).assertSuccess()
            fixture.sessions.removeDirectory("/workspace", setOf(id), beforeRemove = mockk<suspend () -> Result<Unit, String>> {
                    coEvery { this@mockk.invoke() } coAnswers { Result.Success(Unit) }
                },
                removeRecords = mockk<() -> Result<Unit, String>> {
                    every { this@mockk.invoke() } answers { Result.Failure("Records could not be removed") }
                }).assertFailure()
            assertSame(context, fixture.registry.context(id).assertSuccess())
            assertTrue(fixture.transports.first().closed)
            assertTrue(fixture.sessions.send("Retry on this context"))
            assertEquals(2, fixture.transports.size)
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun staleContextCommandsCannotTargetTheCurrentConversation() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            val firstId = requireNotNull(fixture.sessions.state.value.chat.sessionId)
            fixture.sessions.select(null).assertSuccess()
            runCurrent()
            fixture.transports.single().ready()
            runCurrent()
            val project = fixture.repository.create("Current", "current").assertSuccess()
            fixture.sessions.select(project.id).assertSuccess()
            val currentId = requireNotNull(fixture.sessions.state.value.chat.sessionId)
            runCurrent()
            fixture.transports.last().ready()
            runCurrent()
            val first = fixture.sessions.context(firstId).assertSuccess()
            assertFalse(first.send(ChatPrompt("Stale prompt", emptyList())))
            first.loadOlder()
            runCurrent()
            assertTrue(fixture.transports.all { transport -> transport.commands().none { it.type == "prompt" || it.type == "load_history" } })
            assertTrue(fixture.sessions.context(currentId).assertSuccess().send(ChatPrompt("Current prompt", emptyList())))
            runCurrent()
            assertEquals(listOf("Current prompt"), fixture.transports.last().commands().filter { it.type == "prompt" }.map { it.message })
            assertTrue(fixture.transports.first().commands().none { it.type == "prompt" })
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun navigationAndElapsedTimeRetainBothConversationsAndTheirHistory() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            fixture.sessions.select(null).assertSuccess()
            runCurrent()
            val firstConnection = fixture.transports.single()
            firstConnection.ready("First conversation history")
            runCurrent()
            val firstId = requireNotNull(fixture.sessions.state.value.chat.sessionId)
            val firstContext = fixture.registry.context(firstId).assertSuccess()
            val firstSession = firstContext.open().assertSuccess()
            val project = fixture.repository.create("Second", "second").assertSuccess()
            fixture.sessions.select(project.id).assertSuccess()
            runCurrent()
            val secondConnection = fixture.transports.last()
            secondConnection.ready("Second conversation history")
            runCurrent()
            val secondId = requireNotNull(fixture.sessions.state.value.chat.sessionId)
            val secondContext = fixture.registry.context(secondId).assertSuccess()
            val secondSession = secondContext.open().assertSuccess()
            advanceTimeBy(86_400_000)
            runCurrent()
            fixture.sessions.select(null).assertSuccess()
            runCurrent()
            assertSame(firstContext, fixture.registry.context(firstId).assertSuccess())
            assertSame(firstSession, firstContext.open().assertSuccess())
            assertEquals(listOf("First conversation history"), fixture.sessions.state.value.chat.messages.map { it.text })
            fixture.sessions.select(project.id).assertSuccess()
            runCurrent()
            assertSame(secondContext, fixture.registry.context(secondId).assertSuccess())
            assertSame(secondSession, secondContext.open().assertSuccess())
            assertEquals(listOf("Second conversation history"), fixture.sessions.state.value.chat.messages.map { it.text })
            assertEquals(2, fixture.transports.size)
            assertFalse(firstConnection.closed)
            assertFalse(secondConnection.closed)
            ProjectManager(fixture.sessions, fixture.repository, mockk<ScheduleTasks> { coEvery { this@mockk.deleteForDirectory(any()) } coAnswers {
                Result.Success(Unit)
            } }).delete(project.id).assertSuccess()
            runCurrent()
            assertTrue(secondConnection.closed)
            assertFalse(firstConnection.closed)
            fixture.registry.context(secondId).assertFailure()
            assertSame(firstContext, fixture.registry.context(firstId).assertSuccess())
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun selectionPublishesTheSelectedContextBeforeReturning() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            val project = fixture.repository.create("Selected", "selected").assertSuccess()
            fixture.sessions.select(project.id).assertSuccess()
            val selectedId = requireNotNull(fixture.sessions.state.value.chat.sessionId)
            assertEquals(project.id, fixture.sessions.state.value.projects.selectedId)
            assertEquals(selectedId, fixture.registry.context(selectedId).assertSuccess().state.value.chat.sessionId)
            fixture.sessions.select(project.id).assertSuccess()
            val replacementId = requireNotNull(fixture.sessions.state.value.chat.sessionId)
            assertEquals(selectedId, replacementId)
            assertEquals(replacementId, fixture.registry.context(replacementId).assertSuccess().state.value.chat.sessionId)
            assertEquals(project.id, fixture.sessions.state.value.projects.selectedId)
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun scheduledConversationsReuseTheirChatAndPreserveOtherSelectedChats() = runTest {
        val fixture = Fixture(testScheduler)
        val proceed = CompletableDeferred<Unit>()
        try {
            runCurrent()
            val firstId = requireNotNull(fixture.sessions.state.value.chat.sessionId)
            val first = fixture.registry.context(firstId).assertSuccess()
            assertSame(first, fixture.registry.context(firstId).assertSuccess())
            fixture.sessions.select(null).assertSuccess()
            runCurrent()
            fixture.transports.single().ready(history = "Personal history")
            runCurrent()
            val project = fixture.repository.create("Second", "second").assertSuccess()
            fixture.sessions.select(project.id).assertSuccess()
            runCurrent()
            fixture.transports.last().ready()
            runCurrent()
            val selected = fixture.sessions.state.value.chat
            val scheduled = backgroundScope.async {
                fixture.sessions.withScheduledTurn("/workspace") { turn ->
                    val opened = turn.open().assertSuccess()
                    proceed.await()
                    var scheduledId: String? = null
                    assertTrue(turn.submit(opened, "Background prompt", mockk<PromptDispatch> {
                        every { this@mockk.invoke(any(), any()) } answers {
                            scheduledId = firstArg()
                            Result.Success(secondArg<() -> Boolean>()())
                        }
                    }).assertSuccess())
                    assertEquals(firstId, scheduledId)
                    assertTrue(scheduledId != selected.sessionId)
                    assertEquals(listOf("Background prompt"), first.state.value.chat.messages.map { it.text })
                    assertEquals(selected, fixture.sessions.state.value.chat)
                    turn.finish()
                    Result.Success(Unit)
                }
            }
            runCurrent()
            assertEquals(3, fixture.transports.size)
            assertTrue(fixture.transports.first().closed)
            fixture.transports.last().ready()
            runCurrent()
            proceed.complete(Unit)
            scheduled.await().assertSuccess()
            runCurrent()
            assertEquals(listOf("Background prompt"), first.state.value.chat.messages.map { it.text })
            assertEquals(selected, fixture.sessions.state.value.chat)
        } finally { proceed.complete(Unit); fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aPromptSubmittedDuringStartupIsSentOnceAndKeepsTheFirstSubmission() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            val image = ChatImage("/attachments/queued.png", "image/png")
            assertTrue(fixture.sessions.send("First prompt", listOf(image)))
            assertFalse(fixture.sessions.send("Do not replace the first prompt"))
            runCurrent()
            val connection = fixture.transports.single()
            assertEquals(ChatPhase.Starting, fixture.sessions.state.value.chat.phase)
            val displayed = fixture.sessions.state.value.chat.messages.last()
            assertEquals("First prompt", displayed.text)
            assertEquals(listOf(image), displayed.content.filterIsInstance<ChatContent.Image>().map { it.image })
            assertTrue(connection.commands().none { it.type == "prompt" })
            connection.ready()
            runCurrent()
            assertEquals(listOf("First prompt"), connection.commands().filter { it.type == "prompt" }.map { it.message })
            assertEquals(ChatPhase.Responding, fixture.sessions.state.value.chat.phase)
            assertFalse(fixture.sessions.send("Do not interrupt the current turn"))
            connection.respond(connection.commands().first { it.type == "get_state" })
            runCurrent()
            assertEquals(1, connection.commands().count { it.type == "prompt" })
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun historyRequestedDuringStartupIsLoadedAfterTheConversationBecomesReady() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            fixture.sessions.loadOlder()
            runCurrent()
            val connection = fixture.transports.single()
            assertTrue(connection.commands().none { it.type == "load_history" })
            connection.ready()
            runCurrent()
            val command = connection.commands().single { it.type == "load_history" }
            assertEquals("older-page", command.before)
            assertTrue(fixture.sessions.state.value.chat.loadingHistory)
            connection.respond(command, hasOlder = false)
            runCurrent()
            assertFalse(fixture.sessions.state.value.chat.loadingHistory)
            assertFalse(fixture.sessions.state.value.chat.hasOlderMessages)
            assertEquals(1, connection.commands().count { it.type == "load_history" })
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aQueuedPromptSurvivesAStartupFailureAndCanBeRetriedOnANewConnection() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            assertTrue(fixture.sessions.send("Retry this prompt"))
            runCurrent()
            val first = fixture.transports.single()
            first.rejectStartup()
            runCurrent()
            assertEquals(ChatPhase.Failed, fixture.sessions.state.value.chat.phase)
            assertEquals("Retry this prompt", fixture.sessions.state.value.chat.rejectedPrompt?.text)
            assertTrue(fixture.sessions.send("Retry this prompt"))
            runCurrent()
            assertEquals(2, fixture.transports.size)
            assertTrue(first.closed)
            fixture.transports.last().ready()
            runCurrent()
            assertEquals(listOf("Retry this prompt"), fixture.transports.last().commands().filter { it.type == "prompt" }.map { it.message })
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aStartedConversationBlocksBackupAndClosingAfterInitializationRejectsItsContext() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            fixture.sessions.providerContext().assertSuccess()
            fixture.sessions.select(null).assertSuccess()
            runCurrent()
            var uploaded = false
            fixture.sessions.whenQuiescent { uploaded = true; Result.Success(Unit) }.assertFailure()
            assertFalse(uploaded)
            fixture.transports.single().ready()
            runCurrent()
            fixture.sessions.whenQuiescent { uploaded = true; Result.Success(Unit) }.assertSuccess()
            assertTrue(uploaded)
            fixture.sessions.close()
            assertEquals("The project session is unavailable.", fixture.sessions.providerContext().assertFailure())
            assertEquals("The session is closed.", fixture.sessions.select(null).assertFailure())
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aRejectedScheduledDispatchCanRetryWithoutDuplicatingThePrompt() = runTest {
        val fixture = Fixture(testScheduler)
        val continueTurn = CompletableDeferred<Unit>()
        val submitted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        try {
            runCurrent()
            val scheduled = backgroundScope.async {
                fixture.sessions.withScheduledTurn("/workspace") { turn ->
                    val opened = turn.open().assertSuccess()
                    continueTurn.await()
                    assertEquals("Dispatch unavailable", turn.submit(opened, "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                Result.Failure("Dispatch unavailable")
            } }).assertFailure())
                    assertFalse(turn.submit(opened, "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                Result.Success(false)
            } }).assertSuccess())
                    assertTrue(turn.submit(opened, "Task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                Result.Success(send())
            } }).assertSuccess())
                    submitted.complete(Unit)
                    finish.await()
                    turn.finish()
                    Result.Success(Unit)
                }
            }
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready()
            runCurrent()
            continueTurn.complete(Unit)
            runCurrent()
            assertTrue(submitted.isCompleted)
            assertEquals(listOf("Task"), connection.commands().filter { it.type == "prompt" }.map { it.message })
            finish.complete(Unit)
            scheduled.await().assertSuccess()
            assertTrue(connection.closed)
            fixture.sessions.whenQuiescent { Result.Success(Unit) }.assertSuccess()
        } finally { continueTurn.complete(Unit); finish.complete(Unit); fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun startupAndHistoryLoadingPreventScheduledDispatchUntilTheyFinish() = runTest {
        val fixture = Fixture(testScheduler)
        val loaded = CompletableDeferred<Unit>()
        val historyLoaded = CompletableDeferred<Unit>()
        val submitted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var dispatched = 0
        try {
            runCurrent()
            val scheduled = backgroundScope.async {
                fixture.sessions.withScheduledTurn("/workspace") { turn ->
                    val opened = turn.open().assertSuccess()
                    val dispatch = mockk<PromptDispatch> {
            every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                dispatched++; Result.Success(send())
            }
        }
                    assertFalse(turn.submit(opened, "Task", dispatch).assertSuccess())
                    loaded.await()
                    opened.loadOlder()
                    assertFalse(turn.submit(opened, "Task", dispatch).assertSuccess())
                    historyLoaded.await()
                    assertTrue(turn.submit(opened, "Task", dispatch).assertSuccess())
                    submitted.complete(Unit)
                    finish.await()
                    turn.finish()
                    Result.Success(Unit)
                }
            }
            runCurrent()
            val connection = fixture.transports.single()
            assertEquals(0, dispatched)
            connection.ready()
            runCurrent()
            loaded.complete(Unit)
            runCurrent()
            assertEquals(0, dispatched)
            connection.respond(connection.commands().single { it.type == "load_history" })
            runCurrent()
            historyLoaded.complete(Unit)
            runCurrent()
            assertTrue(submitted.isCompleted)
            assertEquals(1, dispatched)
            assertEquals(1, connection.commands().count { it.type == "prompt" })
            finish.complete(Unit)
            scheduled.await().assertSuccess()
        } finally { loaded.complete(Unit); historyLoaded.complete(Unit); finish.complete(Unit); fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun unreadableFolderAssignmentsRejectScheduledWorkWithoutOpeningAConversation() = runTest {
        val fixture = Fixture(testScheduler, unreadableFolders = true)
        try {
            runCurrent()
            var entered = false
            assertTrue(fixture.sessions.withScheduledTurn("/tmp/project") { entered = true; Result.Success(Unit) }
                .assertFailure().isNotBlank())
            assertFalse(entered)
            assertTrue(fixture.transports.isEmpty())
            fixture.sessions.withScheduledTurn("/workspace") { Result.Success(Unit) }.assertSuccess()
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aRetiredScheduledConnectionCannotDispatchIntoItsReplacement() = runTest {
        val fixture = Fixture(testScheduler)
        val dispatch = CompletableDeferred<Unit>()
        val submitted = CompletableDeferred<Unit>()
        val replace = CompletableDeferred<Unit>()
        try {
            runCurrent()
            val scheduled = backgroundScope.async {
                fixture.sessions.withScheduledTurn("/workspace") { turn ->
                    val retired = turn.open().assertSuccess()
                    dispatch.await()
                    assertTrue(turn.submit(retired, "Accepted task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                Result.Success(send())
            } }).assertSuccess())
                    submitted.complete(Unit)
                    replace.await()
                    val replacement = turn.open().assertSuccess()
                    runCurrent()
                    assertTrue(retired !== replacement)
                    var dispatched = false
                    turn.submit(retired, "Stale task", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                dispatched = true; Result.Success(true)
            } }).assertFailure()
                    assertFalse(dispatched)
                    assertFalse(fixture.transports.last().closed)
                    assertTrue(turn.open().assertSuccess() === replacement)
                    Result.Success(Unit)
                }
            }
            runCurrent()
            fixture.transports.single().ready()
            runCurrent()
            dispatch.complete(Unit)
            submitted.await()
            fixture.transports.single().rejectStartup()
            runCurrent()
            replace.complete(Unit)
            scheduled.await().assertSuccess()
            assertEquals(2, fixture.transports.size)
            assertTrue(fixture.transports.first().closed)
            assertTrue(fixture.transports.last().closed)
            runCurrent()
            assertEquals(ChatPhase.Ready, fixture.sessions.state.value.chat.phase)
        } finally { dispatch.complete(Unit); replace.complete(Unit); fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun deletionBlocksAnExistingTurnAndFailureRestoresItsUsability() = runTest {
        val fixture = Fixture(testScheduler)
        val inspect = CompletableDeferred<Unit>()
        val inspected = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val deleteResult = CompletableDeferred<Result<Unit, String>>()
        val submitted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        try {
            runCurrent()
            val project = fixture.repository.create("Project", "project").assertSuccess()
            fixture.sessions.select(project.id).assertSuccess()
            runCurrent()
            val connection = fixture.transports.single()
            connection.ready()
            runCurrent()
            val scheduled = backgroundScope.async {
                fixture.sessions.withScheduledTurn("/projects/project") { turn ->
                    val opened = turn.open().assertSuccess()
                    inspect.await()
                    turn.open().assertFailure()
                    var dispatched = false
                    turn.submit(opened, "Blocked", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                dispatched = true; Result.Success(true)
            } }).assertFailure()
                    assertFalse(dispatched)
                    assertFalse(fixture.sessions.send("Blocked"))
                    fixture.sessions.loadOlder()
                    inspected.complete(Unit)
                    resume.await()
                    assertTrue(turn.open().assertSuccess() === opened)
                    assertTrue(turn.submit(opened, "Retry", mockk<PromptDispatch> { every { this@mockk.invoke(any(), any()) } answers {
                val send = secondArg<() -> Boolean>()
                Result.Success(send())
            } }).assertSuccess())
                    submitted.complete(Unit)
                    finish.await()
                    turn.finish()
                    Result.Success(Unit)
                }
            }
            runCurrent()
            val scheduledConnection = fixture.transports.last()
            assertSame(connection, scheduledConnection)
            val deletion = backgroundScope.async {
                ProjectManager(fixture.sessions, fixture.repository, mockk<ScheduleTasks> { coEvery { this@mockk.deleteForDirectory(any()) } coAnswers {
                deleteResult.await()
            } }).delete(project.id)
            }
            runCurrent()
            inspect.complete(Unit)
            runCurrent()
            assertTrue(inspected.isCompleted)
            assertTrue(connection.commands().none { it.type == "load_history" })
            deleteResult.complete(Result.Failure("Schedule removal failed"))
            deletion.await().assertFailure()
            resume.complete(Unit)
            runCurrent()
            assertTrue(submitted.isCompleted)
            assertEquals(listOf("Retry"), scheduledConnection.commands().filter { it.type == "prompt" }.map { it.message })
            finish.complete(Unit)
            scheduled.await().assertSuccess()
            assertEquals(project.id, fixture.repository.state.value.selectedId)
        } finally {
            inspect.complete(Unit); resume.complete(Unit); finish.complete(Unit); deleteResult.complete(Result.Failure("Stopped"))
            fixture.sessions.close(); runCurrent()
        }
    }

    @Test
    fun deletingAParentCancelsNestedScheduledWorkAndPreservesTheSelectedSibling() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            val removed = fixture.repository.create("Removed", "removed").assertSuccess()
            val sibling = fixture.repository.create("Sibling", "sibling").assertSuccess()
            fixture.sessions.select(sibling.id).assertSuccess()
            runCurrent()
            val selected = fixture.transports.single()
            selected.ready()
            runCurrent()
            val scheduled = backgroundScope.async {
                fixture.sessions.withScheduledTurn<Unit>("/projects/removed/nested") { turn ->
                    turn.open().assertSuccess()
                    awaitCancellation()
                }
            }
            runCurrent()
            val nested = fixture.transports.last()
            nested.ready()
            runCurrent()
            ProjectManager(fixture.sessions, fixture.repository, mockk<ScheduleTasks> { coEvery { this@mockk.deleteForDirectory(any()) } coAnswers {
                Result.Success(Unit)
            } }).delete(removed.id).assertSuccess()
            runCurrent()
            assertTrue(scheduled.isCancelled)
            assertTrue(nested.closed)
            assertFalse(selected.closed)
            assertEquals(sibling.id, fixture.repository.state.value.selectedId)
            assertEquals(listOf(sibling.id), fixture.repository.state.value.projects.map { it.id })
            assertEquals(ChatPhase.Ready, fixture.sessions.state.value.chat.phase)
            fixture.sessions.whenQuiescent { Result.Success(Unit) }.assertSuccess()
        } finally { fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun aScheduledTurnProtectsItsChatFromBackupUntilItFinishes() = runTest {
        val fixture = Fixture(testScheduler)
        val release = CompletableDeferred<Unit>()
        try {
            runCurrent()
            val previousId = fixture.sessions.state.value.chat.sessionId
            val scheduled = backgroundScope.async {
                fixture.sessions.withScheduledTurn("/workspace") { release.await(); Result.Success(Unit) }
            }
            runCurrent()
            var backedUp = false
            fixture.sessions.whenQuiescent { backedUp = true; Result.Success(Unit) }.assertFailure()
            assertFalse(backedUp)
            assertTrue(fixture.transports.isEmpty())
            assertEquals(previousId, fixture.sessions.state.value.chat.sessionId)
            release.complete(Unit)
            scheduled.await().assertSuccess()
            fixture.sessions.whenQuiescent { backedUp = true; Result.Success(Unit) }.assertSuccess()
            assertTrue(backedUp)
            assertEquals(previousId, fixture.sessions.state.value.chat.sessionId)
            assertTrue(fixture.transports.isEmpty())
        } finally { release.complete(Unit); fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun cancellingAQueuedRunDoesNotCreateAnotherSavedConversation() = runTest {
        val fixture = Fixture(testScheduler)
        val release = CompletableDeferred<Unit>()
        try {
            runCurrent()
            val project = fixture.repository.create("Project", "queued").assertSuccess()
            val first = backgroundScope.async {
                fixture.sessions.withScheduledTurn("/projects/queued") { release.await(); Result.Success(Unit) }
            }
            runCurrent()
            val saved = fixture.repository.sessionIds(project).assertSuccess()
            var entered = false
            val second = backgroundScope.async {
                fixture.sessions.withScheduledTurn("/projects/queued") { entered = true; Result.Success(Unit) }
            }
            runCurrent()
            assertFalse(entered)
            second.cancelAndJoin()
            assertEquals(saved, fixture.repository.sessionIds(project).assertSuccess())
            assertFalse(entered)
            release.complete(Unit)
            first.await().assertSuccess()
            fixture.sessions.whenQuiescent { Result.Success(Unit) }.assertSuccess()
        } finally { release.complete(Unit); fixture.sessions.close(); runCurrent() }
    }

    @Test
    fun nativeBusyStartupBlocksBackupUntilItsIdleSnapshotArrives() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            runCurrent()
            fixture.sessions.select(null).assertSuccess()
            runCurrent()
            val connection = fixture.transports.single()
            connection.respond(connection.commands().first { it.type == "get_state" }, busy = true)
            runCurrent()
            assertEquals(ChatPhase.Starting, fixture.sessions.state.value.chat.phase)
            assertEquals(ChatPhase.Responding, fixture.sessions.state.value.lifecycle)
            var entered = false
            val scheduled = backgroundScope.async {
                fixture.sessions.withScheduledTurn("/workspace") { entered = true; Result.Success(Unit) }
            }
            runCurrent()
            assertFalse(entered)
            fixture.sessions.whenQuiescent { Result.Success(Unit) }.assertFailure()
            connection.respond(connection.commands().first { it.type == "get_messages" }, busy = true)
            runCurrent()
            assertEquals(ChatPhase.Responding, fixture.sessions.state.value.chat.phase)
            assertTrue(fixture.sessions.state.value.chat.agentBusy)
            fixture.sessions.whenQuiescent { Result.Success(Unit) }.assertFailure()
            assertFalse(fixture.sessions.send("Wait for native work"))
            connection.events.send(appJson.encodeToString(SessionEvent(type = "snapshot", data = SessionResponseData(
                thinkingLevel = "off", activity = "idle", activityMessage = ""))))
            runCurrent()
            assertEquals(ChatPhase.Ready, fixture.sessions.state.value.chat.phase)
            assertFalse(fixture.sessions.state.value.chat.agentBusy)
            scheduled.await().assertSuccess()
            assertTrue(entered)
            fixture.sessions.whenQuiescent { Result.Success(Unit) }.assertSuccess()
        } finally { fixture.sessions.close(); runCurrent() }
    }

    private class Fixture(scheduler: TestCoroutineScheduler, unreadableFolders: Boolean = false, beforeSession: () -> Unit = {}) {
        private val app = RuntimeEnvironment.getApplication()
        private val storage = AgentStorage(app).also {
            if (unreadableFolders) { it.sessions.mkdirs(); File(it.sessions, "folders.json").writeText("invalid") }
        }
        val repository = StoredProjectRepository(ProjectStore(app, storage = storage), ChatIdentityStore(app), storage)
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val device = DeviceTestOwners(dispatcher).deviceControl
        private val reservations = mockk<AgentHostGateway> { coEvery { protectStorage(any()) } returns Result.Success("storage"); every { releaseStorage(any()) } returns Unit; every { prepareBackup() } returns Result.Success(Unit) }
        val transports = mutableListOf<Transport>()
        val registry = ProjectSessionRegistry(createSession = mockk<ConversationSessionFactory> { every { this@mockk.invoke(any()) } answers {
                val location = firstArg<SessionLocation>()
                beforeSession()
                val transport = Transport().also { transports.add(it) }
                conversationSession(origin = location.origin, savedId = location.id, directory = location.directory, cwd = location.cwd, deviceControl = device,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
                Result.Success(run {
                val commandOutput = transport.output
                var resourceClosed = false
                every { events(any()) } returns flow { for (event in transport.events) emit(appJson.parseToJsonElement(event).jsonObject) }
                every { send(any(), any()) } answers {
                    val command = secondArg<JsonObject>()
                    captureResult({ it.message ?: "Could not write to the session." }) {
                        commandOutput.write((command.toString() + "\n").toByteArray())
                        commandOutput.flush()
                        if (command["type"].toString() == "\"clear\"") transport.respondToClear(appJson.decodeFromString(command.toString()))
                    }
                }
                every { close(any()) } answers {
                    if (!resourceClosed) {
                        resourceClosed = true
                        captureResult("Could not close the session.") {
                transport.close()
                Unit
             }
                    }
                    Unit
                }
                coEvery { awaitClosed(any()) } returns Result.Success(Unit)
                AgentWorkerId("worker")
            })

            }
        })
            } }, dispatcher = dispatcher)
        val sessions = ProjectChats(repository = repository, host = reservations, registry = registry, dispatcher = dispatcher)
    }

    private class Transport {
        val events = Channel<String>(Channel.UNLIMITED)
        val output = ByteArrayOutputStream()
        var closed = false
            private set

        fun commands(): List<SessionCommand> = output.toString(Charsets.UTF_8).lineSequence()
            .filter { it.isNotBlank() }.map { appJson.decodeFromString<SessionCommand>(it) }.toList()

        suspend fun ready(history: String? = null) = respond(commands().first { it.type == "get_messages" }, history = history)

        fun respondToClear(command: SessionCommand) {
            events.trySend(appJson.encodeToString(SessionEvent(type = "response", id = command.id,
                command = "clear", success = true, data = SessionResponseData(
                    thinkingLevel = "off", activity = "idle", activityMessage = ""))))
        }

        suspend fun respond(command: SessionCommand, hasOlder: Boolean = true, busy: Boolean = false, history: String? = null) {
            events.send(appJson.encodeToString(SessionEvent(type = "response", id = command.id,
                command = command.type, success = true, data = SessionResponseData(
                    messages = history?.let { listOf(SessionMessage("user", listOf(SessionContent("text", it)), id = "saved-history")) }.orEmpty(),
                    thinkingLevel = "off", activity = if (busy) "working" else "idle", activityMessage = "", isBusy = busy,
                    historyCursor = if (hasOlder) "older-page" else null, hasOlderMessages = hasOlder))))
        }

        suspend fun rejectStartup() {
            events.send(appJson.encodeToString(SessionEvent(type = "fatal", error = "Workspace unavailable")))
        }

        fun close() { closed = true; events.close() }
    }
}
