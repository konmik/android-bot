package com.zoffl.mybot.app.gateway.pi

import com.zoffl.mybot.app.gateway.PiRuntimeInstaller
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PiHostProcessTest {
    @Test
    fun stalledInstallationFailsEveryWaiterAtTheSharedStartupDeadline() = runTest {
        val installed = MutableStateFlow<Result<File, String>?>(null)
        val installer = mockk<PiRuntimeInstaller> {
            coEvery { awaitInstalledRoot() } coAnswers { installed.filterNotNull().first() }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = mockk<AppDispatchers> { every { io } returns dispatcher }
        val process = PiHostProcess(mockk(), installer, dispatchers)
        val results = mutableListOf<Result<Unit, String>>()
        var read: Result<String, String>? = null

        try {
            backgroundScope.launch { results += process.awaitReady() }
            backgroundScope.launch { read = process.readLine() }
            advanceTimeBy(299_999)
            backgroundScope.launch { results += process.awaitReady() }
            runCurrent()
            assertEquals(emptyList<Result<Unit, String>>(), results)
            assertNull(read)

            advanceTimeBy(1)
            runCurrent()

            val failure = Result.Failure("Pi startup timed out.")
            assertEquals(listOf(failure, failure), results)
            assertEquals(Result.Failure("Pi closed its output."), read)

            installed.value = Result.Failure("Installation failed.")
            runCurrent()
            assertEquals(failure, process.awaitReady())
        } finally {
            installed.value = Result.Failure("Installation failed.")
            runCurrent()
        }
    }
}
