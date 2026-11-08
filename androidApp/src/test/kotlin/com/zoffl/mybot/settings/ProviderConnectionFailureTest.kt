package com.zoffl.mybot.settings

import io.mockk.every

import kotlinx.serialization.json.jsonObject

import kotlinx.serialization.json.JsonObject

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import io.mockk.*
import com.zoffl.mybot.testDeviceControl
import android.app.Application
import android.util.AtomicFile
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.assertIs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.gateway.settings.ProviderSettings

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ProviderConnectionFailureTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun failedCredentialInitializationCanRetryWithoutReplacingExistingAuthentication() {
        var unavailable = true
        val credentials = File(temporary.root, "auth.json")
        val settings = ProviderSettings(spyk(AtomicFile(credentials)) {
            every { startWrite() } answers {
                if (unavailable) throw IOException("Credential storage unavailable")
                callOriginal()
            }
        })
        assertEquals("Could not save provider credentials.", settings.initialize().assertFailure())
        assertFalse(credentials.exists())
        unavailable = false
        settings.initialize().assertSuccess()
        assertEquals("{}", credentials.readText())
        credentials.writeText("{\"saved\":true}")
        settings.initialize().assertSuccess()
        assertEquals("{\"saved\":true}", credentials.readText())
    }

    @Test
    fun factoryCancellationReleasesTheOwnerAndPreservesCancellation() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = testDeviceControl(ioDispatcher)
        val cancellation = FactoryCancellation("factory cancelled")
        var owner = ""
        val client = ProviderTestClient(mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {
                Result.Success(ProviderContext())
            } },
            deviceControl = deviceControl,
            ioDispatcher = ioDispatcher,
            host = mockk<AgentHostGateway> { coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                val registered = thirdArg<String>()
                owner = registered
            throw cancellation
            } })
        try {
            val observed = try {
                client.load().assertFailure()
                null
            } catch (error: CancellationException) { error }
            assertSame(cancellation, observed)
            assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
            assertEquals(Readiness.Loading, client.state.value)
        } finally { client.close() }
    }

    @Test
    fun factoryFailureReleasesEveryAttemptedOwner() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = testDeviceControl(ioDispatcher)
        val owners = mutableListOf<String>()
        val client = ProviderTestClient(mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {
                Result.Success(ProviderContext())
            } },
            deviceControl = deviceControl,
            ioDispatcher = ioDispatcher,
            host = mockk<AgentHostGateway> { coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                val owner = thirdArg<String>()
                owners.add(owner)
            Result.Failure("unavailable")
            } })
        try {
            repeat(2) { assertEquals("unavailable", client.load().assertFailure()) }
            assertEquals(2, owners.size)
            assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
            assertEquals("unavailable", assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value).state.error)
            owners.forEach { assertEquals("invalid_owner", deviceControl.displayPolicy(it).assertFailure().code) }
            assertFalse(assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value).state.working)
        } finally { client.close() }
    }

    @Test
    fun closingDuringAcquisitionClosesTheLateConnectionAndReleasesItsOwner() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = testDeviceControl(ioDispatcher)
        val release = CompletableDeferred<Unit>()
        var owner = ""
        var closures = 0
        var readers = 0
        val client = ProviderTestClient(mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {
                Result.Success(ProviderContext())
            } },
            deviceControl = deviceControl,
            ioDispatcher = ioDispatcher,
            host = mockk<AgentHostGateway> { coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                val registered = thirdArg<String>()
                owner = registered
            release.await()
            Result.Success(run {
                    val commandOutput = ByteArrayOutputStream()
                    var resourceClosed = false
                    every { events(any()) } returns flow { val source = ByteArrayInputStream(byteArrayOf()); source.bufferedReader().use { lines -> for (line in lines.lineSequence()) if (line.isNotBlank()) emit(appJson.parseToJsonElement(line).jsonObject) } }
                    every { send(any(), any()) } answers {
                        val frame = secondArg<JsonObject>()
                        captureResult({ it.message ?: "Provider settings stopped." }) {
                            commandOutput.write((frame.toString() + "\n").toByteArray())
                            commandOutput.flush()
                        }
                    }
                    every { close(any()) } answers {
                        if (!resourceClosed) { resourceClosed = true;
                closures++
                deviceControl.unregister(registered)
                Unit
             }
                        Unit
                    }
                    coEvery { awaitClosed(any()) } returns Result.Success(Unit)
                    AgentWorkerId("provider")
                })
            } })
        val waiting = backgroundScope.async { client.load() }
        runCurrent()
        assertTrue(owner.isNotEmpty())
        client.close()
        runCurrent()
        assertTrue(waiting.isCancelled)
        client.state.first { it == Readiness.NotSetUp }
        assertEquals(Readiness.NotSetUp, client.state.value)
        release.complete(Unit)
        runCurrent()
        assertEquals(1, closures)
        assertEquals(0, readers)
        assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
        client.close()
        assertEquals(1, closures)
    }

    @Test
    fun cancellingAcquisitionReleasesTheLateConnectionAndAllowsAnotherRequest() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = testDeviceControl(ioDispatcher)
        val release = CompletableDeferred<Unit>()
        var owner = ""
        var attempts = 0
        var closures = 0
        val client = ProviderTestClient(mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {
                Result.Success(ProviderContext())
            } },
            deviceControl = deviceControl,
            ioDispatcher = ioDispatcher,
            host = mockk<AgentHostGateway> { coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                val registered = thirdArg<String>()
                attempts++
            owner = registered
            if (attempts == 1) {
                release.await()
                Result.Success(run {
                    val commandOutput = ByteArrayOutputStream()
                    var resourceClosed = false
                    every { events(any()) } returns flow { val source = ByteArrayInputStream(byteArrayOf()); source.bufferedReader().use { lines -> for (line in lines.lineSequence()) if (line.isNotBlank()) emit(appJson.parseToJsonElement(line).jsonObject) } }
                    every { send(any(), any()) } answers {
                        val frame = secondArg<JsonObject>()
                        captureResult({ it.message ?: "Provider settings stopped." }) {
                            commandOutput.write((frame.toString() + "\n").toByteArray())
                            commandOutput.flush()
                        }
                    }
                    every { close(any()) } answers {
                        if (!resourceClosed) { resourceClosed = true;
                closures++
                    deviceControl.unregister(registered)
                Unit
             }
                        Unit
                    }
                    coEvery { awaitClosed(any()) } returns Result.Success(Unit)
                    AgentWorkerId("provider")
                })
            } else Result.Failure("retry")
            } })
        try {
            val waiting = backgroundScope.async { client.refresh() }
            runCurrent()
            val firstOwner = owner
            waiting.cancel()
            release.complete(Unit)
            runCurrent()
            assertTrue(waiting.isCancelled)
            assertEquals(1, closures)
            assertEquals("invalid_owner", deviceControl.displayPolicy(firstOwner).assertFailure().code)
            assertEquals("retry", client.refresh().assertFailure())
            assertEquals(2, attempts)
            assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
        } finally { client.close() }
    }

    private class FactoryCancellation(val origin: String) : CancellationException(origin)
}
