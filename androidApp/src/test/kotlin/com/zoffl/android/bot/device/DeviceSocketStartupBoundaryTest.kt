package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockDispatchers
import org.junit.After
import org.junit.Before
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = DeviceSocketStartupBoundaryTest.NativeApplication::class)
class DeviceSocketStartupBoundaryTest {
    @Before
    fun mockSocketOperations() {
        mockkStatic(Os::class)
        every { Os.chmod(any<String>(), any<Int>()) } answers {
            val path = firstArg<String>()
            if (File(path).name == "device-control") {
                assertTrue(File(path).isDirectory)
                assertEquals(448, secondArg<Int>())
            }
        }
        every { Os.shutdown(any<FileDescriptor>(), any<Int>()) } returns Unit
        mockkConstructor(LocalSocket::class)
        every { anyConstructed<LocalSocket>().shutdownInput() } returns Unit
        every { anyConstructed<LocalSocket>().bind(any<LocalSocketAddress>()) } answers {
            app.boundPaths.add(firstArg<LocalSocketAddress>().name)
            app.bindFailure?.let { throw it }
        }
        every { anyConstructed<LocalSocket>().close() } answers {
            app.closed++
            app.closeFailure?.let { throw it }
        }
    }

    @After
    fun releaseSocketMocks() {
        unmockkStatic(Os::class)
        unmockkConstructor(LocalSocket::class)
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication

    @Test
    fun anExistingFileCannotBecomeTheSocketDirectory() = withGateway { gateway, context ->
        File(context.filesDir, "device-control").writeText("owned file")
        assertEquals("Could not create the device control socket directory.", gateway.retain().assertFailure())
        assertTrue(app.boundPaths.isEmpty())
    }

    @Test
    fun aNonemptyDirectoryCannotBeReplacedWithTheSocket() = withGateway { gateway, context ->
        val directory = File(context.filesDir, "device-control/control.sock").apply { mkdirs() }
        File(directory, "owned").writeText("preserve")
        assertEquals("Could not replace the device control socket.", gateway.retain().assertFailure())
        assertEquals("preserve", File(directory, "owned").readText())
        assertTrue(app.boundPaths.isEmpty())
    }

    @Test
    fun aNativeBindingFailureClosesTheAttemptAndAllowsAnotherAttempt() = withGateway { gateway, context ->
        for (message in listOf("Address already in use", null)) {
            app.bindFailure = IOException(message)
            assertEquals(message ?: "Could not start the device control socket.", gateway.retain().assertFailure())
        }
        assertEquals(2, app.closed)
        assertEquals(listOf(File(context.filesDir, "device-control/control.sock").absolutePath,
            File(context.filesDir, "device-control/control.sock").absolutePath), app.boundPaths)
    }

    @Test
    fun anOldSocketPathIsRemovedBeforeBindingAnotherListener() = withGateway { gateway, context ->
        val directory = File(context.filesDir, "device-control").apply { mkdirs() }
        val socket = File(directory, "control.sock").apply { writeText("stale socket path") }
        assertEquals("Address already in use", gateway.retain().assertFailure())
        assertEquals(false, socket.exists())
        assertEquals(1, app.closed)
    }

    @Test
    fun socketCloseFailureDoesNotReplaceTheOriginalBindingError() = withGateway { gateway, _ ->
        app.closeFailure = IOException("Close failed")
        assertEquals("Address already in use", gateway.retain().assertFailure())
        assertEquals(1, app.closed)
    }

    @Test
    fun releaseRemovesAnExistingSocketFileAndIgnoresMissingOrDirectoryPaths() = withGateway { gateway, context ->
        gateway.release(DeviceSocketRetentionId("missing"))
        val directory = File(context.filesDir, "device-control").apply { mkdirs() }
        val socket = File(directory, "control.sock").apply { writeText("stale") }
        gateway.release(DeviceSocketRetentionId("missing"))
        assertEquals(false, socket.exists())
        check(socket.mkdir())
        gateway.release(DeviceSocketRetentionId("missing"))
        assertTrue(socket.isDirectory)
    }

    @Test
    fun duplicatesBoundDescriptorAndClosesTemporarySocketBeforeListening() = withGateway { gateway, context ->
        val original = FileDescriptor()
        val duplicated = FileDescriptor()
        var closedServer = 0
        var closedDuplicate = 0
        app.bindFailure = null
        every { anyConstructed<LocalSocket>().bind(any<LocalSocketAddress>()) } answers {
            val path = firstArg<LocalSocketAddress>().name
            app.boundPaths.add(path)
            File(path).writeText("bound")
        }
        every { anyConstructed<LocalSocket>().fileDescriptor } returns original
        every { Os.dup(original) } returns duplicated
        every { Os.close(duplicated) } answers { closedDuplicate++ }
        every { Os.chmod(match { File(it).name == "control.sock" }, 384) } throws IOException("Chmod failed")
        mockkConstructor(LocalServerSocket::class)
        try {
            every { anyConstructed<LocalServerSocket>().fileDescriptor } returns duplicated
            every { anyConstructed<LocalServerSocket>().close() } answers { closedServer++ }
            assertEquals("Chmod failed", gateway.retain().assertFailure())
            assertEquals(1, app.closed)
            assertEquals(1, closedServer)
            assertEquals(0, closedDuplicate)
            assertEquals(false, File(context.filesDir, "device-control/control.sock").exists())
        } finally {
            unmockkConstructor(LocalServerSocket::class)
        }
    }

    @Test
    fun balancedRetainAndReleaseKeepsSocketOpenUntilFinalRelease() = withGateway(Dispatchers.IO) { gateway, context ->
        val original = FileDescriptor()
        val duplicated = FileDescriptor()
        val releaseAccept = CountDownLatch(1)
        var closedServer = 0
        app.bindFailure = null
        every { anyConstructed<LocalSocket>().bind(any<LocalSocketAddress>()) } answers {
            val path = firstArg<LocalSocketAddress>().name
            app.boundPaths.add(path)
            File(path).writeText("bound")
        }
        every { anyConstructed<LocalSocket>().fileDescriptor } returns original
        every { Os.dup(original) } returns duplicated
        mockkConstructor(LocalServerSocket::class)
        try {
            every { anyConstructed<LocalServerSocket>().fileDescriptor } returns duplicated
            every { anyConstructed<LocalServerSocket>().accept() } answers {
                releaseAccept.await()
                throw IOException("Closed")
            }
            every { anyConstructed<LocalServerSocket>().close() } answers {
                closedServer++
                releaseAccept.countDown()
            }
            val first = gateway.retain().assertSuccess()
            val second = gateway.retain().assertSuccess()
            assertEquals(1, app.boundPaths.size)
            gateway.release(first)
            assertEquals(0, closedServer)
            assertTrue(File(context.filesDir, "device-control/control.sock").exists())
            gateway.release(second)
            assertEquals(1, closedServer)
            assertEquals(false, File(context.filesDir, "device-control/control.sock").exists())
        } finally {
            releaseAccept.countDown()
            unmockkConstructor(LocalServerSocket::class)
        }
    }

    private fun withGateway(
        ioDispatcher: CoroutineDispatcher? = null,
        block: suspend (DeviceSocketGateway, Context) -> Unit,
    ) = runTest {
        val root = File(app.cacheDir, "socket-startup").apply { mkdirs() }
        val context = spyk(ContextWrapper(app)) {
            every { filesDir } returns root
        }
        val main = StandardTestDispatcher(testScheduler)
        val io = ioDispatcher ?: main
        try { block(DeviceSocketGateway(AgentStorage(context, mockDispatchers(io, main)), mockDispatchers(io, main)), context) }
        finally { check(root.deleteRecursively()) }
    }

    class NativeApplication : Application() {
        val boundPaths = mutableListOf<String>()
        var bindFailure: IOException? = IOException("Address already in use")
        var closeFailure: IOException? = null
        var closed = 0
    }

}
