package com.zoffl.mybot.app.gateway.pi

import android.app.Application
import com.zoffl.mybot.app.gateway.PiRuntimeInstaller
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class PiHostProcessTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @After
    fun tearDown() {
        unmockkStatic("com.zoffl.mybot.app.gateway.pi.PiHostProcessKt")
    }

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

    @Test
    fun failedInstallationMarksProcessUnavailableAndClosesChannels() = runBlocking {
        val installer = mockk<PiRuntimeInstaller> {
            coEvery { awaitInstalledRoot() } returns Result.Failure("Runtime missing.")
        }
        val process = PiHostProcess(mockk(), installer, AppDispatchers())

        withTimeout(5.seconds) {
            assertEquals(Result.Failure("Runtime missing."), process.awaitReady())
            assertEquals(Result.Failure("Pi closed its output."), process.readLine())
            assertEquals(Result.Failure("Could not write to Pi."), process.writeLine("ping"))
        }
    }

    @Test
    fun streamsReadyAndEchoedLinesUntilProcessExits() = runBlocking {
        val script = """
            import sys
            print("not json", flush=True)
            print('{"type":"status"}', flush=True)
            print('{"type":"ready"}', flush=True)
            print('{"type":"ready"}', flush=True)
            line = sys.stdin.readline().strip()
            print(f"echo:{line}", flush=True)
        """.trimIndent()
        val cache = temporary.newFolder()
        val process = startPythonProcess(script, cache)

        withTimeout(5.seconds) {
            assertEquals(Result.Success(Unit), process.awaitReady())
            assertEquals(Result.Success("not json"), process.readLine())
            assertEquals(Result.Success("""{"type":"status"}"""), process.readLine())
            assertEquals(Result.Success("""{"type":"ready"}"""), process.readLine())
            assertEquals(Result.Success(Unit), process.writeLine("hello"))
            assertEquals(Result.Success("echo:hello"), process.readLine())
            assertEquals(Result.Failure("Pi closed its output."), process.readLine())
            awaitTempDirectoryCleaned(cache)
        }
    }

    @Test
    fun exitingCleanlyBeforeReadyReportsStoppedProcess() = runBlocking {
        val cache = temporary.newFolder()
        val process = startPythonProcess("import sys; sys.exit(0)", cache)

        withTimeout(5.seconds) {
            assertEquals(Result.Failure("The Pi process stopped."), process.awaitReady())
            assertEquals(Result.Failure("Pi closed its output."), process.readLine())
            awaitTempDirectoryCleaned(cache)
        }
    }

    @Test
    fun nonZeroExitReportsStderrTextAndFallsBackToExitCode() = runBlocking {
        val stderrCache = temporary.newFolder()
        val withStderr = startPythonProcess("import sys; sys.stderr.write('  fatal host error \\n'); sys.exit(7)", stderrCache)
        withTimeout(5.seconds) {
            assertEquals(Result.Failure("fatal host error"), withStderr.awaitReady())
            awaitTempDirectoryCleaned(stderrCache)
        }

        val silentCache = temporary.newFolder()
        val withoutStderr = startPythonProcess("import sys; sys.exit(9)", silentCache)
        withTimeout(5.seconds) {
            assertEquals(Result.Failure("Pi exited with code 9."), withoutStderr.awaitReady())
            awaitTempDirectoryCleaned(silentCache)
        }
    }

    @Test
    fun closingStdoutWhileAliveBeforeReadyFailsStartupAndStopsProcess() = runBlocking {
        val cache = temporary.newFolder()
        val process = startPythonProcess("import os, time; os.close(1); time.sleep(30)", cache)

        withTimeout(5.seconds) {
            assertEquals(Result.Failure("Pi closed its output before it was ready."), process.awaitReady())
            assertEquals(Result.Failure("Pi closed its output."), process.readLine())
            awaitTempDirectoryCleaned(cache)
        }
    }

    @Test
    fun unstartableProcessReportsStartupFailure() = runBlocking {
        val cache = temporary.newFolder()
        val missingExecutable = File(temporary.root, "missing-executable").absolutePath
        val process = startProcess(listOf(missingExecutable), cache)

        withTimeout(5.seconds) {
            val result = process.awaitReady()
            assertTrue(result is Result.Failure && result.error.isNotBlank())
            awaitTempDirectoryCleaned(cache)
        }
    }

    private fun startPythonProcess(script: String, cache: File): PiHostProcess {
        val scriptFile = File(temporary.newFolder(), "host.py").apply { writeText(script) }
        return startProcess(listOf("python", "-u", scriptFile.absolutePath), cache)
    }

    private fun startProcess(arguments: List<String>, cache: File): PiHostProcess {
        val files = temporary.newFolder()
        val runtimeRoot = temporary.newFolder()
        val app = mockk<Application> {
            every { filesDir } returns files
            every { cacheDir } returns cache
        }
        val installer = mockk<PiRuntimeInstaller> {
            coEvery { awaitInstalledRoot() } returns Result.Success(runtimeRoot)
        }
        mockkStatic("com.zoffl.mybot.app.gateway.pi.PiHostProcessKt")
        every { piHostInvocation(any(), any(), any(), any(), any()) } returns ProotInvocation(
            arguments = arguments,
            environment = System.getenv(),
        )
        return PiHostProcess(app, installer, AppDispatchers())
    }

    private suspend fun awaitTempDirectoryCleaned(cache: File) {
        while (!cache.listFiles().isNullOrEmpty()) {
            delay(10)
        }
    }
}
