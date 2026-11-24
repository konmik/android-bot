package com.zoffl.mybot.app.stateful.session

import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiHost
import com.zoffl.mybot.app.gateway.PiHostState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

class SessionRegistryTest {
    private val storage = mockk<ProjectStorage>()
    private val pi = mockk<PiGateway>()
    private val hostState = MutableStateFlow<PiHostState>(PiHostState.Running)
    private val host = mockk<PiHost> {
        every { state } returns hostState
    }

    @Test
    fun concurrentLookupsReuseOneSessionForTheResolvedWorkingDirectory() = runTest {
        val registry = registry()
        val cwd = "/projects/example/chat"
        val alias = "/projects/example/./chat"
        val release = MutableStateFlow(false)
        val observations = mutableListOf<Result<PiSession, String>>()
        val sessionState = PiSessionState("chat-id")
        coEvery { storage.resolveChatDirectory(any()) } coAnswers {
            release.first { it }
            Result.Success(cwd)
        }
        coEvery { pi.getSessionState(cwd) } returns Result.Success(sessionState)

        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            observations.add(registry.resolve(cwd))
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            observations.add(registry.resolve(alias))
        }
        release.value = true
        first.join()
        second.join()

        val session = (registry.resolve(cwd) as Result.Success).value
        assertEquals(listOf(Result.Success(session), Result.Success(session)), observations)
        assertEquals(SessionState.Ready(sessionState), session.state.first { it !is SessionState.Loading })
        coVerify(exactly = 1) { pi.getSessionState(cwd) }
    }

    @Test
    fun differentWorkingDirectoriesResolveDifferentSessions() = runTest {
        val registry = registry()
        val first = "/projects/example/first"
        val second = "/projects/example/second"
        val firstState = PiSessionState("first-id")
        val secondState = PiSessionState("second-id")
        coEvery { storage.resolveChatDirectory(first) } returns Result.Success(first)
        coEvery { storage.resolveChatDirectory(second) } returns Result.Success(second)
        coEvery { pi.getSessionState(first) } returns Result.Success(firstState)
        coEvery { pi.getSessionState(second) } returns Result.Success(secondState)

        val firstSession = (registry.resolve(first) as Result.Success).value
        val secondSession = (registry.resolve(second) as Result.Success).value

        assertNotSame(firstSession, secondSession)
        assertEquals(SessionState.Ready(firstState), firstSession.state.first { it !is SessionState.Loading })
        assertEquals(SessionState.Ready(secondState), secondSession.state.first { it !is SessionState.Loading })
    }

    private fun TestScope.registry(): SessionRegistry {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = mockk<AppDispatchers> {
            every { io } returns dispatcher
        }
        return SessionRegistry(storage, pi, host, dispatchers)
    }
}
