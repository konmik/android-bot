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
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertFailure
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.android.bot.stateful.device.DeviceSocketServer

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
        mockkConstructor(LocalSocket::class)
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
    fun reportsNotStartedBeforeStart() = withServer { server, _ ->
        assertEquals("Device control has not started.", server.state.value.status.assertFailure())
    }

    @Test
    fun anExistingFileCannotBecomeTheSocketDirectory() = withServer { server, context ->
        File(context.filesDir, "device-control").writeText("owned file")
        assertEquals("Could not create the device control socket directory.", server.start().assertFailure())
        assertEquals("Could not create the device control socket directory.", server.state.value.status.assertFailure())
        assertTrue(app.boundPaths.isEmpty())
    }

    @Test
    fun aNonemptyDirectoryCannotBeReplacedWithTheSocket() = withServer { server, context ->
        val directory = File(context.filesDir, "device-control/control.sock").apply { mkdirs() }
        File(directory, "owned").writeText("preserve")
        assertEquals("Could not replace the device control socket.", server.start().assertFailure())
        assertEquals("preserve", File(directory, "owned").readText())
        assertTrue(app.boundPaths.isEmpty())
    }

    @Test
    fun aNativeBindingFailureClosesTheAttemptAndAllowsAnotherAttempt() = withServer { server, context ->
        for (message in listOf("Address already in use", null)) {
            app.bindFailure = IOException(message)
            assertEquals(message ?: "Could not start the device control socket.", server.start().assertFailure())
        }
        assertEquals(2, app.closed)
        assertEquals(listOf(File(context.filesDir, "device-control/control.sock").absolutePath,
            File(context.filesDir, "device-control/control.sock").absolutePath), app.boundPaths)
    }

    @Test
    fun anOldSocketPathIsRemovedBeforeBindingAnotherListener() = withServer { server, context ->
        val directory = File(context.filesDir, "device-control").apply { mkdirs() }
        val socket = File(directory, "control.sock").apply { writeText("stale socket path") }
        assertEquals("Address already in use", server.start().assertFailure())
        assertEquals(false, socket.exists())
        assertEquals(1, app.closed)
    }

    @Test
    fun socketCloseFailureDoesNotReplaceTheOriginalBindingError() = withServer { server, _ ->
        app.closeFailure = IOException("Close failed")
        assertEquals("Address already in use", server.start().assertFailure())
        assertEquals(1, app.closed)
    }

    @Test
    fun closeRemovesAnExistingSocketFileAndIgnoresMissingOrDirectoryPaths() = withServer { server, context ->
        server.close()
        val directory = File(context.filesDir, "device-control").apply { mkdirs() }
        val socket = File(directory, "control.sock").apply { writeText("stale") }
        server.close()
        assertEquals(false, socket.exists())
        check(socket.mkdir())
        server.close()
        assertTrue(socket.isDirectory)
    }

    @Test
    fun duplicatesBoundDescriptorAndClosesTemporarySocketBeforeListening() = withServer { server, _ ->
        val original = FileDescriptor()
        val duplicated = FileDescriptor()
        var closedServer = 0
        var closedDuplicate = 0
        app.bindFailure = null
        every { anyConstructed<LocalSocket>().fileDescriptor } returns original
        every { Os.dup(original) } returns duplicated
        every { Os.close(duplicated) } answers { closedDuplicate++ }
        every { Os.chmod(match { File(it).name == "control.sock" }, 384) } throws IOException("Chmod failed")
        mockkConstructor(LocalServerSocket::class)
        try {
            every { anyConstructed<LocalServerSocket>().close() } answers { closedServer++ }
            assertEquals("Chmod failed", server.start().assertFailure())
            assertEquals(1, app.closed)
            assertEquals(1, closedServer)
            assertEquals(0, closedDuplicate)
        } finally {
            unmockkConstructor(LocalServerSocket::class)
        }
    }

    private fun withServer(block: suspend (DeviceSocketServer, Context) -> Unit) = runTest {
        val root = File(app.cacheDir, "socket-startup").apply { mkdirs() }
        val context = spyk(ContextWrapper(app)) {
            every { filesDir } returns root
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        try { block(DeviceSocketServer(AgentStorage(context, mockDispatchers(dispatcher)), mockk(), mockDispatchers(dispatcher)), context) }
        finally { check(root.deleteRecursively()) }
    }

    class NativeApplication : Application() {
        val boundPaths = mutableListOf<String>()
        var bindFailure: IOException? = IOException("Address already in use")
        var closeFailure: IOException? = null
        var closed = 0
    }

}
