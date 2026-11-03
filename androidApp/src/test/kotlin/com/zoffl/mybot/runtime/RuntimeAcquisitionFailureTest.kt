package com.zoffl.mybot.runtime

import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher

import android.content.Context

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import android.app.Application
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.testDeviceControl
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.runtime.AgentEnvironment
import com.zoffl.mybot.gateway.runtime.AgentRuntimeFactory
import com.zoffl.mybot.gateway.runtime.AgentRuntime
import com.zoffl.mybot.gateway.runtime.AgentRuntimePool
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.AgentStorage

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RuntimeAcquisitionFailureTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun workspaceAndSessionCreationFailuresCloseAnUnusedHost() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = testDeviceControl(dispatcher)
        for (blocked in listOf("workspace", "sessions")) {
            Host().use { host ->
                val storage = AgentStorage(mockk<Context> { every { filesDir } returns temporary.newFolder() })
                assertTrue(storage.root.mkdirs())
                assertTrue(File(storage.root, blocked).createNewFile())
                val pool = host.pool(dispatcher)
                val error = AgentEnvironment(storage, pool, deviceControl, dispatcher).open(null, UUID.randomUUID().toString(), "owner").assertFailure()
                assertEquals(if (blocked == "workspace") "Could not create the workspace." else "Could not create the session.", error)
                assertFalse(host.isAlive)
            }
        }
    }

    @Test
    fun cancellationClosesAnUnusedHostAndPreservesItsIdentity() = runTest {
        Host().use { host ->
            val pool = host.pool(StandardTestDispatcher(testScheduler))
            val cancellation = CancellationException("cancelled acquisition")
            val observed = try {
                pool.use<Unit> { throw cancellation }.assertFailure()
                null
            } catch (error: CancellationException) { error }
            assertSame(cancellation, observed)
            assertFalse(host.isAlive)
        }
    }

    @Test
    fun failedAcquisitionDoesNotCloseAnExistingRuntimeOwner() = runTest {
        Host().use { host ->
            val pool = host.pool(StandardTestDispatcher(testScheduler))
            val owner = pool.retain().assertSuccess()
            try {
                assertEquals("failed", pool.use<Unit> { Result.Failure("failed") }.assertFailure())
                assertTrue(host.isAlive)
            } finally { owner.close() }
            assertFalse(host.isAlive)
        }
    }

    private class Host : AutoCloseable {
        private var accepting = true
        private var owners = 0

        val process = mockk<Process>()
        private val runtime = mockk<AgentRuntime> {
            every { isAccepting() } answers { accepting }
            every { closeIfUnused() } answers { if (owners == 0) process.destroy() }
            every { retain() } answers {
                check(accepting)
                owners++
                var released = false
                Result.Success(mockk<AutoCloseable> {
                    every { close() } answers {
                        if (!released) {
                            released = true
                            owners--
                            if (owners == 0) process.destroy()
                        }
                    }
                })
            }
        }
        init {
            every { process.isAlive } answers { accepting }
            every { process.destroy() } answers { accepting = false }
        }

        val isAlive get() = process.isAlive

        fun pool(dispatcher: CoroutineDispatcher): AgentRuntimePool {
            val launch = mockk<suspend () -> Result<Process, String>>()
            coEvery { launch() } returns Result.Success(process)
            val factory = mockk<AgentRuntimeFactory>()
            every { factory.invoke(any<Process>()) } returns runtime
            val launcher = mockk<AgentProcessLauncher> {
                coEvery { this@mockk.launch(any(), any(), any(), any(), any()) } coAnswers { launch() }
            }
            return AgentRuntimePool(launcher, factory, AgentRuntimeReservations(), dispatcher)
        }

        override fun close() = process.destroy()
    }
}
