package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.chat.ChatProjects
import com.zoffl.mybot.projects.ProjectSessionsState
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.ModelReadiness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRouteViewModelTest {
    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun readyService() = AppStateService(AppState(modelReadiness = ModelReadiness.Ready,
        credentialStatus = CredentialStatus.Stored(CredentialKind.Pin), deviceControlConnected = true))

    private class Projects : ChatProjects {
        override val state = MutableStateFlow(ProjectSessionsState())
        val selections = mutableListOf<String?>()
        var pending: CompletableDeferred<Unit>? = null
        var clears = 0
        override suspend fun select(projectId: String?): Result<Unit, String> {
            selections += projectId
            pending?.await()
            state.value = ProjectSessionsState(chat = ChatState(sessionId = projectId ?: "open-chat"))
            return Result.Success(Unit)
        }
        override suspend fun clear(): Result<Unit, String> { clears++; state.value = ProjectSessionsState(chat = ChatState(sessionId = "cleared")); return Result.Success(Unit) }
    }

    @Test fun theEntryLoadsItsOwnLaunchArgumentAndRestoresItWhenResumed() = runTest {
        val projects = Projects()
        val first = ChatRouteViewModel(readyService(), "first", projects)
        val second = ChatRouteViewModel(readyService(), "second", projects)
        first.resume()
        assertEquals("first", first.state.value.sessionId)
        first.pause()
        second.resume()
        assertEquals("second", second.state.value.sessionId)
        assertEquals("first", first.state.value.sessionId)
        second.pause()
        first.resume()
        assertEquals(listOf("first", "second", "first"), projects.selections)
        assertEquals("first", first.state.value.sessionId)
    }

    @Test fun leavingCancelsAnUnfinishedSelection() = runTest {
        val projects = Projects().also { it.pending = CompletableDeferred() }
        val model = ChatRouteViewModel(readyService(), "project", projects)
        model.resume()
        assertTrue(model.state.value.loading)
        model.pause()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertNull(model.state.value.sessionId)
        assertNull(projects.state.value.chat.sessionId)
    }

    @Test fun clearIsOwnedByTheChatAndUpdatesItsSession() {
        val projects = Projects()
        val model = ChatRouteViewModel(readyService(), null, projects)
        model.resume()
        model.clear()
        assertEquals(1, projects.clears)
        assertEquals("cleared", model.state.value.sessionId)
        assertFalse(model.state.value.loading)
    }

    @Test fun selectionWaitsForRequiredSetupWithoutChangingOtherScreenState() = runTest {
        val service = AppStateService()
        val projects = Projects()
        val model = ChatRouteViewModel(service, "project", projects)
        model.resume()
        assertTrue(projects.selections.isEmpty())
        service.update { readyService().state.value }
        runCurrent()
        assertEquals(listOf("project"), projects.selections)
        assertEquals("project", model.state.value.sessionId)
    }
    @Test fun readinessLossBelongsToTheChatEntry() = runTest {
        val service = readyService()
        val model = ChatRouteViewModel(service, "project", Projects())
        model.resume()
        service.update { it.copy(deviceControlConnected = false) }
        runCurrent()
        assertTrue(model.state.value.setupRequired)
        assertFalse(service.state.value.deviceControlConnected)
    }

    @Test fun reselectionRetainsTheComposerSessionAndBlocksClearUntilItCompletes() = runTest {
        val projects = Projects()
        val model = ChatRouteViewModel(readyService(), "project", projects)
        model.resume()
        model.pause()
        projects.pending = CompletableDeferred()
        model.resume()
        assertEquals("project", model.state.value.sessionId)
        assertTrue(model.state.value.loading)
        model.clear()
        assertEquals(0, projects.clears)
        projects.pending!!.complete(Unit)
        runCurrent()
        assertFalse(model.state.value.loading)
        model.clear()
        assertEquals(1, projects.clears)
    }

}
