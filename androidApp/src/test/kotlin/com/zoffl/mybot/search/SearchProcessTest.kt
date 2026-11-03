package com.zoffl.mybot.search

import com.zoffl.mybot.gateway.runtime.AgentStorage

import com.zoffl.mybot.gateway.search.SearchProcess

import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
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
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchProcessTest {
    @get:Rule val files = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val request = buildJsonObject { put("operation", "catalogue") }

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
        assertTrue(child.destroyed)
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
            assertTrue(child.destroyed)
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
                assertTrue(child.destroyed)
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
        assertFalse(child.destroyed)
        acquired.complete(child.process)
        action.join()
        assertTrue(action.isCancelled)
        assertTrue(child.destroyed)
        assertTrue(File(files.root, "search").listFiles().orEmpty().isEmpty())
    }
}

private class SearchChild(
    private val stdout: InputStream = ByteArrayInputStream("{}".toByteArray()),
    private val stderr: InputStream = ByteArrayInputStream(byteArrayOf()),
    private val stdin: OutputStream? = null,
    private val exit: Int = 0,
) {
    val sent = ByteArrayOutputStream()
    var destroyed = false
        private set
    val process = mockk<Process> {
        every { inputStream } returns stdout
        every { errorStream } returns stderr
        every { outputStream } returns (stdin ?: sent)
        every { waitFor() } returns exit
        every { exitValue() } returns exit
        every { isAlive() } returns false
        every { destroy() } answers { destroyed = true }
    }
}
