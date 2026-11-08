package com.zoffl.mybot.projects

import android.content.Context

import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import io.mockk.*
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import android.app.Application
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import com.zoffl.mybot.stateful.projects.SessionLocation
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectSessionRegistryStateTest {
    @Test
    fun replacingTheSameIdUpdatesTheComposedChatSubscription() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app)
        val repository = StoredProjectRepository(ProjectStore(app, storage = storage), ChatIdentityStore(app), storage)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val registry = ProjectSessionRegistry(mockk<ConversationSessionFactory> {
            every { this@mockk.invoke(any()) } throws IllegalStateException("No connection should open.")
        }, dispatcher)
        val chats = ProjectChats(repository, mockk<AgentHostGateway>(), registry, dispatcher)
        try {
            runCurrent()
            val id = chats.state.value.chat.sessionId!!
            val first = registry.context(id).assertSuccess()
            assertSame(first, registry.resolve(SessionLocation(id, null, "/workspace", ConversationOrigin.OpenChat)).assertSuccess())
            registry.remove(setOf(id))
            val replacement = registry.resolve(SessionLocation(id, null, "/workspace", ConversationOrigin.OpenChat)).assertSuccess()
            assertNotSame(first, replacement)
            replacement.fail("Replacement context")
            runCurrent()
            assertEquals("Replacement context", chats.state.value.chat.error)
            assertEquals(id, chats.state.value.chat.sessionId)
        } finally { chats.close() }
    }

    @Test
    fun repositoryChangesPublishAlongsideTheSelectedChatAndLifecycle() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app)
        val repository = StoredProjectRepository(ProjectStore(app, storage = storage), ChatIdentityStore(app), storage)
        val sessions = ProjectChats(repository = repository, host = mockk<AgentHostGateway>(), registry = ProjectSessionRegistry(createSession = mockk<ConversationSessionFactory> { every { this@mockk.invoke(any()) } answers {
                error("This test does not open a conversation.")
            } }, dispatcher = StandardTestDispatcher(testScheduler)),  dispatcher = StandardTestDispatcher(testScheduler))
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
            repository.create("Notes", "notes").assertSuccess()
            runCurrent()
            assertEquals(originalId, sessions.state.value.projects.chatSessionId.assertSuccess())
            assertEquals(selectedChat, sessions.state.value.chat)
            assertEquals(ChatPhase.NotStarted, sessions.state.value.lifecycle)
        } finally { sessions.close() }
    }
}
