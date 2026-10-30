package com.zoffl.mybot.runtime

import android.app.Application
import com.zoffl.mybot.device.AdbConnection
import com.zoffl.mybot.device.AdbInputLeases
import com.zoffl.mybot.device.AdbSetup
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.DeviceOwnerPolicies
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RuntimeAcquisitionFailureTest {
    private val reservations = AgentRuntimeReservations()
    private val connection = AdbConnection(AdbInputLeases())
    private val policies = DeviceOwnerPolicies()
    private val deviceControl = DeviceControl(connection, AdbSetup(connection), HiddenApps(connection, policies), policies)
    private val runtimeFactory = AgentRuntimeFactory { child -> AgentRuntime(child, reservations, deviceControl) }
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun workspaceAndSessionCreationFailuresCloseAnUnusedHost() = runBlocking {
        for (blocked in listOf("workspace", "sessions")) {
            Host().use { host ->
                val storage = AgentStorage(temporary.newFolder())
                assertTrue(storage.root.mkdirs())
                assertTrue(File(storage.root, blocked).createNewFile())
                val pool = AgentRuntimePool.create({ Result.Success(host) }, runtimeFactory, reservations)
                val error = AgentEnvironment(storage, pool, deviceControl).open(null, UUID.randomUUID().toString(), "owner").assertFailure()
                assertEquals(if (blocked == "workspace") "Could not create the workspace." else "Could not create the session.", error)
                assertFalse(host.isAlive)
            }
        }
    }

    @Test
    fun cancellationClosesAnUnusedHostAndPreservesItsIdentity() = runBlocking {
        Host().use { host ->
            val pool = AgentRuntimePool.create({ Result.Success(host) }, runtimeFactory, reservations)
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
    fun failedAcquisitionDoesNotCloseAnExistingRuntimeOwner() = runBlocking {
        Host().use { host ->
            val pool = AgentRuntimePool.create({ Result.Success(host) }, runtimeFactory, reservations)
            val owner = pool.retain().assertSuccess()
            try {
                assertEquals("failed", pool.use<Unit> { Result.Failure("failed") }.assertFailure())
                assertTrue(host.isAlive)
            } finally { owner.close() }
            assertFalse(host.isAlive)
        }
    }

    private class Host : Process(), AutoCloseable {
        private val alive = AtomicBoolean(true)
        private val stopped = CountDownLatch(1)
        private val input = object : InputStream() {
            private val values = LinkedBlockingQueue<Int>()
            override fun read(): Int = values.take()
            override fun close() { values.add(-1) }
        }
        private val output = object : ByteArrayOutputStream() {
            override fun close() = destroy()
        }
        override fun getInputStream(): InputStream = input
        override fun getOutputStream(): ByteArrayOutputStream = output
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun isAlive() = alive.get()
        override fun waitFor(): Int { stopped.await(); return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit) = stopped.await(timeout, unit)
        override fun exitValue(): Int { check(!isAlive); return 0 }
        override fun destroy() {
            if (alive.compareAndSet(true, false)) {
                input.close()
                stopped.countDown()
            }
        }
        override fun close() = destroy()
    }
}
