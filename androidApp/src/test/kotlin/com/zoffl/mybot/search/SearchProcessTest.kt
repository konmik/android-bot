package com.zoffl.mybot.search

import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.CommandOutput
import com.zoffl.mybot.gateway.runtime.LinuxProcessId
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.search.SearchProcess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SearchProcessTest {
    @get:Rule val files = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val request = buildJsonObject { put("operation", "catalogue") }
    private val id = LinuxProcessId(UUID.randomUUID())
    private val launcher = mockk<LinuxProcesses> {
        coEvery { prepareSearch(any()) } answers {
            assertTrue(firstArg<File>().isDirectory)
            Result.Success(id)
        }
        every { start(id, false) } returns Result.Success(Unit)
        coEvery { send(id, request.toString(), true) } returns Result.Success(Unit)
        coEvery { collect(id, 65537) } returns Result.Success(CommandOutput(0, "{}", ""))
        coEvery { release(id) } returns Result.Success(Unit)
    }

    private fun search(root: File = files.root) =
        SearchProcess(mockk<AgentStorage> { every { temporary } returns root }, dispatcher, launcher)

    private fun remaining() = File(files.root, "search").listFiles().orEmpty().size

    @Test fun sendsJsonAndRemovesTheDirectoryAfterRelease() = runTest(dispatcher) {
        assertEquals(JsonObject(emptyMap()), search().execute(request).assertSuccess())
        coVerify(exactly = 1) { launcher.send(id, request.toString(), true) }
        coVerify(exactly = 1) { launcher.release(id) }
        assertEquals(0, remaining())
    }

    @Test fun launchFailureRemovesThePreparedDirectory() = runTest(dispatcher) {
        coEvery { launcher.prepareSearch(any()) } returns Result.Failure("unavailable")
        assertEquals("unavailable", search().execute(request).assertFailure())
        assertEquals(0, remaining())
    }

    @Test fun invalidTemporaryDirectoryPreventsLaunch() = runTest(dispatcher) {
        assertEquals("Could not prepare search.", search(files.newFile()).execute(request).assertFailure())
        coVerify(exactly = 0) { launcher.prepareSearch(any()) }
    }

    @Test fun nonzeroExitAndMalformedJsonStillReleaseTheProcess() = runTest(dispatcher) {
        for (output in listOf(CommandOutput(2, "", ""), CommandOutput(0, "{", ""))) {
            coEvery { launcher.collect(id, any()) } returns Result.Success(output)
            search().execute(request).assertFailure()
            assertEquals(0, remaining())
        }
        coVerify(exactly = 2) { launcher.release(id) }
    }

    @Test fun inputAndOutputFailuresStillReleaseTheProcess() = runTest(dispatcher) {
        coEvery { launcher.collect(id, any()) } returns Result.Failure("read failed")
        assertEquals("read failed", search().execute(request).assertFailure())
        coEvery { launcher.send(id, any(), true) } returns Result.Failure("write failed")
        assertEquals("write failed", search().execute(request).assertFailure())
        coVerify(exactly = 2) { launcher.release(id) }
        assertEquals(0, remaining())
    }

    @Test fun cancellationDuringHandoffReleasesTheProcessBeforeRemovingItsDirectory() = runTest(dispatcher) {
        val acquiring = CompletableDeferred<Unit>()
        val acquired = CompletableDeferred<Unit>()
        coEvery { launcher.prepareSearch(any()) } coAnswers {
            acquiring.complete(Unit)
            withContext(NonCancellable) { acquired.await() }
            Result.Success(id)
        }
        val action = async { search().execute(request) }
        acquiring.await()
        action.cancel()
        acquired.complete(Unit)
        action.join()
        coVerify(exactly = 1) { launcher.release(id) }
        assertTrue(action.isCancelled)
        assertEquals(0, remaining())
    }

    @Test fun failedReleasePreservesTheDirectoryAndAnyPrimaryFailure() = runTest(dispatcher) {
        coEvery { launcher.release(id) } returns Result.Failure("still running")
        assertEquals("still running", search().execute(request).assertFailure())
        coEvery { launcher.collect(id, any()) } returns Result.Success(CommandOutput(2, "", ""))
        assertEquals("Search process failed.", search().execute(request).assertFailure())
        assertEquals(2, remaining())
    }
}
