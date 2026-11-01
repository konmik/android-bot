package com.zoffl.mybot.projects

import android.app.Application
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import com.zoffl.mybot.stateful.projects.SessionLocation
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.projects.ProjectRepository
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectSessionRegistryStateTest {
    @Test
    fun replacingTheSameIdUpdatesTheComposedChatSubscription() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app.filesDir)
        val repository = ProjectRepository(ProjectStore(app, storage = storage), ChatIdentityStore(app), storage)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val registry = ProjectSessionRegistry({ _, _, _ -> error("No connection should open.") }, { awaitCancellation() }, dispatcher)
        val chats = ProjectChats(repository, AgentRuntimeReservations(), registry, { Result.Success(AutoCloseable {}) }, dispatcher)
        try {
            runCurrent()
            val id = chats.state.value.chat.sessionId!!
            val first = registry.context(id).assertSuccess()
            assertSame(first, registry.resolve(SessionLocation(id, null, "/workspace")).assertSuccess())
            registry.remove(setOf(id))
            val replacement = registry.resolve(SessionLocation(id, null, "/workspace")).assertSuccess()
            assertNotSame(first, replacement)
            replacement.showError("Replacement context")
            runCurrent()
            assertEquals("Replacement context", chats.state.value.chat.error)
            assertEquals(id, chats.state.value.chat.sessionId)
        } finally { chats.close() }
    }

    @Test
    fun repositoryChangesPublishAlongsideTheSelectedChatAndLifecycle() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app.filesDir)
        val repository = ProjectRepository(ProjectStore(app, storage = storage), ChatIdentityStore(app), storage)
        val sessions = ProjectChats(repository = repository, reservations = AgentRuntimeReservations(), registry = ProjectSessionRegistry(createSession = { _, _, _ -> error("This test does not open a conversation.") }, waitForIdle = { awaitCancellation() }, dispatcher = StandardTestDispatcher(testScheduler)), retainRuntime = { Result.Success(AutoCloseable {}) }, dispatcher = StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            val selectedChat = sessions.state.value.chat
            val originalId = sessions.state.value.projects.chatSessionId.assertSuccess()
            val project = repository.create("Calendar", "calendar").assertSuccess()
            runCurrent()
            val added = sessions.state.value
            assertEquals(listOf(project), added.projects.projects)
            assertEquals(selectedChat, added.chat)
            assertEquals(ChatPhase.NotStarted, added.lifecycle)
            repository.clearSession().assertSuccess()
            runCurrent()
            assertNotEquals(originalId, sessions.state.value.projects.chatSessionId.assertSuccess())
            assertEquals(selectedChat, sessions.state.value.chat)
            assertEquals(ChatPhase.NotStarted, sessions.state.value.lifecycle)
        } finally { sessions.close() }
    }
}
