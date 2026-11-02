package com.zoffl.mybot.search

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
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
import com.zoffl.mybot.gateway.search.executeSearch

class SearchProcessTest {
    @get:Rule val files = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val request = buildJsonObject { put("operation", "catalogue") }

    @Test fun sendsTheRequestAndCleansTheProcessAndDirectory() = runTest(dispatcher) {
        val child = SearchChild()
        var launched = false
        val result = executeSearch(request, files.root, dispatcher) { cwd, command, owner ->
            launched = true
            assertEquals("/workspace", cwd)
            assertTrue(command.contains("TMPDIR=/tmp/search/$owner"))
            assertTrue(File(files.root, "search/$owner").isDirectory)
            Result.Success(child)
        }
        assertEquals(JsonObject(emptyMap()), result.assertSuccess())
        assertEquals("run\n$request", child.sent.toString(Charsets.UTF_8))
        assertTrue(launched)
        assertTrue(child.destroyed)
        assertTrue(File(files.root, "search").listFiles().orEmpty().isEmpty())
    }

    @Test fun launchFailureRemovesThePreparedDirectory() = runTest(dispatcher) {
        assertEquals("unavailable", executeSearch(request, files.root, dispatcher) { _, _, _ ->
            Result.Failure("unavailable")
        }.assertFailure())
        assertTrue(File(files.root, "search").listFiles().orEmpty().isEmpty())
    }

    @Test fun anInvalidTemporaryDirectoryDoesNotStartTheProcess() = runTest(dispatcher) {
        val file = files.newFile()
        assertEquals("Could not prepare search.", executeSearch(request, file, dispatcher) { _, _, _ ->
            error("A process must not start without a temporary directory")
        }.assertFailure())
    }

    @Test fun nonzeroExitAndInvalidJsonAreFailuresAndStillCleanUp() = runTest(dispatcher) {
        for (child in listOf(SearchChild(exit = 2), SearchChild(stdout = ByteArrayInputStream("{".toByteArray())))) {
            executeSearch(request, files.root, dispatcher) { _, _, _ -> Result.Success(child) }.assertFailure()
            assertTrue(child.destroyed)
            assertTrue(File(files.root, "search").listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun nativeStreamFailuresAreReturnedAndCleanUpTheChild() = runTest(dispatcher) {
        for (message in listOf<String?>("broken pipe", null)) {
            val badInput = object : InputStream() { override fun read(): Int = throw IOException(message) }
            val badOutput = object : OutputStream() { override fun write(value: Int) { throw IOException(message) } }
            for (child in listOf(SearchChild(stdout = badInput), SearchChild(stderr = badInput), SearchChild(stdin = badOutput))) {
                executeSearch(request, files.root, dispatcher) { _, _, _ -> Result.Success(child) }.assertFailure()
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
            executeSearch(request, files.root, dispatcher) { _, _, _ -> Result.Success(acquired.await()) }
        }
        runCurrent()
        action.cancel()
        assertFalse(child.destroyed)
        acquired.complete(child)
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
) : Process() {
    val sent = ByteArrayOutputStream()
    var destroyed = false
        private set
    override fun getInputStream() = stdout
    override fun getErrorStream() = stderr
    override fun getOutputStream() = stdin ?: sent
    override fun waitFor() = exit
    override fun exitValue() = exit
    override fun isAlive() = false
    override fun destroy() { destroyed = true }
}

