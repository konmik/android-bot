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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PiHostProcessTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @After
    fun tearDown() {
        unmockkStatic("com.zoffl.mybot.app.gateway.pi.PiHostProcessKt")
    }

    @Test
    fun failedInstallationMarksProcessUnavailableAndClosesChannels() = runBlocking {
        val installer = mockk<PiRuntimeInstaller> {
            coEvery { ensureInstalledRoot() } returns Result.Failure("Runtime missing.")
        }
        val process = PiHostProcess(mockk(), installer, AppDispatchers())
        process.start()

        withTimeout(5.seconds) {
            assertEquals(Result.Failure("Runtime missing."), process.awaitReady())
            assertEquals(Result.Failure("Runtime missing."), process.readLine())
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
            assertEquals(Result.Failure("The Pi process stopped."), process.readLine())
            awaitTempDirectoryCleaned(cache)
        }
    }

    @Test
    fun exitingCleanlyBeforeReadyReportsStoppedProcess() = runBlocking {
        val cache = temporary.newFolder()
        val process = startPythonProcess("import sys; sys.exit(0)", cache)

        withTimeout(5.seconds) {
            assertEquals(Result.Failure("The Pi process stopped."), process.awaitReady())
            assertEquals(Result.Failure("The Pi process stopped."), process.readLine())
            awaitTempDirectoryCleaned(cache)
        }
    }

    @Test
    fun nonZeroExitReportsStderrTextAndFallsBackToExitCode() = runBlocking {
        val stderrCache = temporary.newFolder()
        val withStderr = startPythonProcess("import sys; sys.stderr.write('  fatal host error \\n'); sys.exit(7)", stderrCache)
        withTimeout(5.seconds) {
            assertEquals(Result.Failure("fatal host error"), withStderr.awaitReady())
            assertEquals(Result.Failure("fatal host error"), withStderr.readLine())
            awaitTempDirectoryCleaned(stderrCache)
        }

        val silentCache = temporary.newFolder()
        val withoutStderr = startPythonProcess("import sys; sys.exit(9)", silentCache)
        withTimeout(5.seconds) {
            assertEquals(Result.Failure("Pi exited with code 9."), withoutStderr.awaitReady())
            assertEquals(Result.Failure("Pi exited with code 9."), withoutStderr.readLine())
            awaitTempDirectoryCleaned(silentCache)
        }
    }

    @Test
    fun closingStdoutWhileAliveBeforeReadyFailsStartupAndStopsProcess() = runBlocking {
        val cache = temporary.newFolder()
        val process = startPythonProcess("import os, time; os.close(1); time.sleep(30)", cache)

        withTimeout(5.seconds) {
            assertEquals(Result.Failure("Pi closed its output before it was ready."), process.awaitReady())
            assertEquals(Result.Failure("Pi closed its output before it was ready."), process.readLine())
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

    @Test
    fun requestStopTerminatesProcessAndCleansTempDirectory() = runBlocking {
        val script = """
            import time
            print('{"type":"ready"}', flush=True)
            time.sleep(30)
        """.trimIndent()
        val cache = temporary.newFolder()
        val process = startPythonProcess(script, cache)

        withTimeout(5.seconds) {
            assertEquals(Result.Success(Unit), process.awaitReady())
            process.requestStop()
            awaitTempDirectoryCleaned(cache)
            assertEquals(Result.Failure("Pi closed its output."), process.readLine())
            assertEquals(Result.Failure("Could not write to Pi."), process.writeLine("ping"))
        }
    }

    @Test
    fun reportsStoppedBeforeStartAndAllowsIdempotentRequestStop() = runBlocking {
        val process = PiHostProcess(mockk(), mockk(), AppDispatchers())

        withTimeout(5.seconds) {
            assertEquals(Result.Failure("The Pi process stopped."), process.awaitReady())
            assertEquals(Result.Failure("Pi closed its output."), process.readLine())
            assertEquals(Result.Failure("Could not write to Pi."), process.writeLine("ping"))
        }
        process.requestStop()
        process.requestStop()
    }

    @Test
    fun restartsCleanlyAfterStopAndWhenAlreadyRunning() = runBlocking {
        val script = """
            import sys
            print('{"type":"ready"}', flush=True)
            line = sys.stdin.readline().strip()
            print(f"echo:{line}", flush=True)
        """.trimIndent()
        val cache = temporary.newFolder()
        val process = startPythonProcess(script, cache)

        withTimeout(5.seconds) {
            assertEquals(Result.Success(Unit), process.awaitReady())
            process.requestStop()
            assertEquals(Result.Failure("The Pi process stopped."), process.awaitReady())
            awaitTempDirectoryCleaned(cache)

            process.start()
            assertEquals(Result.Success(Unit), process.awaitReady())
            assertEquals(Result.Success(Unit), process.writeLine("second"))
            assertEquals(Result.Success("echo:second"), process.readLine())

            process.start()
            assertEquals(Result.Success(Unit), process.awaitReady())
            assertEquals(Result.Success(Unit), process.writeLine("third"))
            assertEquals(Result.Success("echo:third"), process.readLine())
            assertEquals(Result.Failure("The Pi process stopped."), process.readLine())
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
            coEvery { ensureInstalledRoot() } returns Result.Success(runtimeRoot)
        }
        mockkStatic("com.zoffl.mybot.app.gateway.pi.PiHostProcessKt")
        every { piHostInvocation(any(), any(), any(), any(), any()) } returns ProotInvocation(
            arguments = arguments,
            environment = System.getenv(),
        )
        return PiHostProcess(app, installer, AppDispatchers()).apply { start() }
    }

    private suspend fun awaitTempDirectoryCleaned(cache: File) {
        while (!cache.listFiles().isNullOrEmpty()) {
            delay(10)
        }
    }
}
