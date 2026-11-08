package com.zoffl.mybot.search

import com.zoffl.mybot.gateway.runtime.AgentStorage

import com.zoffl.mybot.gateway.search.SearchProcess

import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import android.app.Application
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Paths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SearchProcessTest {
    @get:Rule val files = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val request = buildJsonObject { put("operation", "catalogue") }

    @Before
    fun nativeProcessIdentity() {
        mockkStatic(Files::class)
        mockkStatic(Os::class)
        every { Files.readAllBytes(Paths.get("/proc/123456/stat")) } returns "123456 (search) S 1 123456 123456 0".toByteArray()
        every { Os.kill(-123456, any()) } returns Unit
        every { Os.kill(-123456, 0) } throws ErrnoException("kill", OsConstants.ESRCH)
    }

    @After
    fun restoreNativeProcessIdentity() {
        unmockkStatic(Files::class)
        unmockkStatic(Os::class)
    }

    @Test fun sendsTheRequestAndCleansTheProcessAndDirectory() = runTest(dispatcher) {
        val child = SearchChild()
        var launched = false
        val result = SearchProcess(mockk<AgentStorage> { every { this@mockk.temporary } returns files.root }, dispatcher, mockk<AgentProcessLauncher> { coEvery { openShell(any<String>(), any<String>(), any<String>()) } coAnswers {
val cwd = arg<String>(0)
val command = arg<String>(1)
val owner = arg<String>(2)
launched = true
            assertEquals("/workspace", cwd)
            assertTrue(command.contains("TMPDIR=/tmp/search/$owner"))
            assertTrue(File(files.root, "search/$owner").isDirectory)
            Result.Success(child.process)
} }).execute(request)
        assertEquals(JsonObject(emptyMap()), result.assertSuccess())
        assertEquals("run\n$request", child.sent.toString(Charsets.UTF_8))
        assertTrue(launched)
        assertTrue(child.streamsClosed)
        assertTrue(File(files.root, "search").listFiles().orEmpty().isEmpty())
    }

    @Test fun launchFailureRemovesThePreparedDirectory() = runTest(dispatcher) {
        assertEquals("unavailable", SearchProcess(mockk<AgentStorage> { every { this@mockk.temporary } returns files.root }, dispatcher, mockk<AgentProcessLauncher> { coEvery { openShell(any<String>(), any<String>(), any<String>()) } coAnswers {
Result.Failure("unavailable")
} }).execute(request).assertFailure())
        assertTrue(File(files.root, "search").listFiles().orEmpty().isEmpty())
    }

    @Test fun anInvalidTemporaryDirectoryDoesNotStartTheProcess() = runTest(dispatcher) {
        val file = files.newFile()
        assertEquals("Could not prepare search.", SearchProcess(mockk<AgentStorage> { every { this@mockk.temporary } returns file }, dispatcher, mockk<AgentProcessLauncher> { coEvery { openShell(any<String>(), any<String>(), any<String>()) } coAnswers {
error("A process must not start without a temporary directory")
} }).execute(request).assertFailure())
    }

    @Test fun nonzeroExitAndInvalidJsonAreFailuresAndStillCleanUp() = runTest(dispatcher) {
        for (child in listOf(SearchChild(exit = 2), SearchChild(stdout = ByteArrayInputStream("{".toByteArray())))) {
            SearchProcess(mockk<AgentStorage> { every { this@mockk.temporary } returns files.root }, dispatcher, mockk<AgentProcessLauncher> { coEvery { openShell(any<String>(), any<String>(), any<String>()) } coAnswers {
Result.Success(child.process)
} }).execute(request).assertFailure()
            assertTrue(child.streamsClosed)
            assertTrue(File(files.root, "search").listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun nativeStreamFailuresAreReturnedAndCleanUpTheChild() = runTest(dispatcher) {
        for (message in listOf<String?>("broken pipe", null)) {
            val badInput = spyk(ByteArrayInputStream(byteArrayOf())) {
                every { read() } throws IOException(message)
                every { read(any<ByteArray>(), any(), any()) } throws IOException(message)
            }
            val badOutput = spyk(ByteArrayOutputStream()) {
                every { write(any<Int>()) } throws IOException(message)
                every { write(any<ByteArray>(), any(), any()) } throws IOException(message)
            }
            for (child in listOf(SearchChild(stdout = badInput), SearchChild(stderr = badInput), SearchChild(stdin = badOutput))) {
                SearchProcess(mockk<AgentStorage> { every { this@mockk.temporary } returns files.root }, dispatcher, mockk<AgentProcessLauncher> { coEvery { openShell(any<String>(), any<String>(), any<String>()) } coAnswers {
Result.Success(child.process)
} }).execute(request).assertFailure()
                assertTrue(child.streamsClosed)
                assertTrue(File(files.root, "search").listFiles().orEmpty().isEmpty())
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun cancellationDuringAcquisitionStillCleansTheAcquiredProcess() = runTest(dispatcher) {
        val acquired = CompletableDeferred<Process>()
        val child = SearchChild()
        val action = async {
            SearchProcess(mockk<AgentStorage> { every { this@mockk.temporary } returns files.root }, dispatcher, mockk<AgentProcessLauncher> { coEvery { openShell(any<String>(), any<String>(), any<String>()) } coAnswers {
Result.Success(acquired.await())
} }).execute(request)
        }
        runCurrent()
        action.cancel()
        assertFalse(child.streamsClosed)
        acquired.complete(child.process)
        action.join()
        assertTrue(action.isCancelled)
        assertTrue(child.streamsClosed)
        assertTrue(File(files.root, "search").listFiles().orEmpty().isEmpty())
    }

    @Test fun cleanupFailureIsReturnedWithoutDeletingUnconfirmedProcessStorage() = runTest(dispatcher) {
        val child = SearchChild()
        every { Os.kill(-123456, OsConstants.SIGTERM) } throws ErrnoException("kill", OsConstants.EPERM)
        val launcher = mockk<AgentProcessLauncher> {
            coEvery { openShell(any(), any(), any()) } returns Result.Success(child.process)
        }
        SearchProcess(mockk<AgentStorage> { every { temporary } returns files.root }, dispatcher, launcher)
            .execute(request).assertFailure()
        assertTrue(child.streamsClosed)
        assertEquals(1, File(files.root, "search").listFiles().orEmpty().size)
    }

    @Test fun searchFailureRemainsTheErrorWhenCleanupAlsoFails() = runTest(dispatcher) {
        val child = SearchChild(exit = 2)
        every { Os.kill(-123456, OsConstants.SIGTERM) } throws ErrnoException("kill", OsConstants.EPERM)
        val launcher = mockk<AgentProcessLauncher> {
            coEvery { openShell(any(), any(), any()) } returns Result.Success(child.process)
        }
        val result = SearchProcess(mockk<AgentStorage> { every { temporary } returns files.root }, dispatcher, launcher).execute(request)
        assertEquals("Search process failed.", result.assertFailure())
        assertTrue(child.streamsClosed)
    }
}

private class SearchChild(
    private val stdout: InputStream = ByteArrayInputStream("{}".toByteArray()),
    private val stderr: InputStream = ByteArrayInputStream(byteArrayOf()),
    private val stdin: OutputStream? = null,
    private val exit: Int = 0,
) {
    val sent = ByteArrayOutputStream()
    private var inputClosed = false
    private var outputClosed = false
    private var errorsClosed = false
    val streamsClosed get() = inputClosed && outputClosed && errorsClosed
    private val output = stdin ?: sent
    private val readOutput = mockk<InputStream> {
        every { available() } answers { stdout.available() }
        every { read() } answers { stdout.read() }
        every { read(any<ByteArray>()) } answers { stdout.read(firstArg<ByteArray>()) }
        every { read(any<ByteArray>(), any(), any()) } answers { stdout.read(firstArg(), secondArg(), thirdArg()) }
        every { close() } answers { inputClosed = true; stdout.close() }
    }
    private val readErrors = mockk<InputStream> {
        every { available() } answers { stderr.available() }
        every { read() } answers { stderr.read() }
        every { read(any<ByteArray>()) } answers { stderr.read(firstArg<ByteArray>()) }
        every { read(any<ByteArray>(), any(), any()) } answers { stderr.read(firstArg(), secondArg(), thirdArg()) }
        every { close() } answers { errorsClosed = true; stderr.close() }
    }
    private val writeInput = mockk<OutputStream> {
        every { write(any<Int>()) } answers { output.write(firstArg<Int>()) }
        every { write(any<ByteArray>()) } answers { output.write(firstArg<ByteArray>()) }
        every { write(any<ByteArray>(), any(), any()) } answers { output.write(firstArg<ByteArray>(), secondArg(), thirdArg()) }
        every { flush() } answers { output.flush() }
        every { close() } answers { outputClosed = true; output.close() }
    }
    val process = mockk<Process> {
        every { inputStream } returns readOutput
        every { errorStream } returns readErrors
        every { outputStream } returns writeInput
        every { waitFor() } returns exit
        every { exitValue() } returns exit
        every { isAlive() } returns false
        every { destroy() } returns Unit
        every { this@mockk.toString() } returns "Process[pid=123456]"
    }
}
