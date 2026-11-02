package com.zoffl.mybot.runtime

import android.app.Application
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.testDeviceControl
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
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
import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.gateway.runtime.AgentEnvironment
import com.zoffl.mybot.gateway.runtime.AgentRuntimeFactory
import com.zoffl.mybot.gateway.runtime.AgentRuntimeHost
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
                val storage = AgentStorage(temporary.newFolder())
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

    private class Host : Process(), AgentRuntimeHost, AutoCloseable {
        private var accepting = true
        private var owners = 0

        fun pool(dispatcher: CoroutineDispatcher) = AgentRuntimePool.create(
            { Result.Success(this) }, AgentRuntimeFactory { this }, AgentRuntimeReservations(), dispatcher,
        )

        override fun isAccepting(): Boolean = accepting

        override fun closeIfUnused() { if (owners == 0) destroy() }

        override fun retain(): Result<AutoCloseable, String> {
            check(accepting)
            owners++
            var released = false
            return Result.Success(AutoCloseable {
                if (!released) {
                    released = true
                    owners--
                    closeIfUnused()
                }
            })
        }

        override fun open(sessionId: String, cwd: String, owner: String, displayPolicy: DisplayPolicy, settings: Boolean): Result<AgentConnection, String> =
            throw AssertionError("Failed preparation must not open a conversation.")

        override fun getInputStream(): InputStream = throw AssertionError("Acquisition must not read process output.")
        override fun getOutputStream(): OutputStream = throw AssertionError("Acquisition must not write process input.")
        override fun getErrorStream(): InputStream = throw AssertionError("Acquisition must not read process diagnostics.")
        override fun isAlive(): Boolean = accepting
        override fun waitFor(): Int = throw AssertionError("Acquisition must not wait for a process.")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = throw AssertionError("Acquisition must not wait for a process.")
        override fun exitValue(): Int { check(!accepting); return 0 }
        override fun destroy() { accepting = false }
        override fun close() = destroy()
    }
}
