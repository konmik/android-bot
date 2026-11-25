package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PiHostTest {
    @Test
    fun stalledInstallationFailsEveryWaiterAtTheSharedStartupDeadline() = runTest {
        val runtimeState = MutableStateFlow<PiRuntimeState>(PiRuntimeState.Installing)
        val installer = mockk<PiRuntimeInstaller> { every { state } returns runtimeState }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = mockk<AppDispatchers> { every { io } returns dispatcher }
        val host = PiHost(mockk(), installer, dispatchers, mockk())
        val results = mutableListOf<Result<Unit, String>>()
        var read: Result<String, String>? = null

        try {
            backgroundScope.launch { results += host.awaitRunning() }
            backgroundScope.launch { read = host.readLine() }
            advanceTimeBy(299_999)
            backgroundScope.launch { results += host.awaitRunning() }
            runCurrent()
            assertEquals(PiHostState.Starting, host.state.value)
            assertEquals(emptyList<Result<Unit, String>>(), results)

            advanceTimeBy(1)
            runCurrent()

            val failure = Result.Failure("Pi startup timed out.")
            assertEquals(PiHostState.Unavailable(failure.error), host.state.value)
            assertEquals(listOf(failure, failure), results)
            assertEquals(Result.Failure("Pi closed its output."), read)

            runtimeState.value = PiRuntimeState.Failed("Installation failed.")
            runCurrent()
            assertEquals(PiHostState.Unavailable(failure.error), host.state.value)
        } finally {
            runtimeState.value = PiRuntimeState.Failed("Installation failed.")
            runCurrent()
        }
    }
}
