package com.zoffl.mybot.device

import org.junit.After
import org.junit.Before
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.every
import io.mockk.spyk
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.sharedModule
import com.zoffl.mybot.util.assertFailure
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.core.module.dsl.singleOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.service.device.DeviceSocketServer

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
            throw app.bindFailure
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
    fun anExistingFileCannotBecomeTheSocketDirectory() = withServer { server, context ->
        File(context.filesDir, "device-control").writeText("owned file")
        assertEquals("Could not create the device control socket directory.", server.start(context).assertFailure())
        assertTrue(app.boundPaths.isEmpty())
    }

    @Test
    fun aNonemptyDirectoryCannotBeReplacedWithTheSocket() = withServer { server, context ->
        val directory = File(context.filesDir, "device-control/control.sock").apply { mkdirs() }
        File(directory, "owned").writeText("preserve")
        assertEquals("Could not replace the device control socket.", server.start(context).assertFailure())
        assertEquals("preserve", File(directory, "owned").readText())
        assertTrue(app.boundPaths.isEmpty())
    }

    @Test
    fun aNativeBindingFailureClosesTheAttemptAndAllowsAnotherAttempt() = withServer { server, context ->
        for (message in listOf("Address already in use", null)) {
            app.bindFailure = IOException(message)
            assertEquals(message ?: "Could not start the device control socket.", server.start(context).assertFailure())
        }
        assertEquals(2, app.closed)
        assertEquals(listOf(File(context.filesDir, "device-control/control.sock").absolutePath,
            File(context.filesDir, "device-control/control.sock").absolutePath), app.boundPaths)
    }

    @Test
    fun anOldSocketPathIsRemovedBeforeBindingAnotherListener() = withServer { server, context ->
        val directory = File(context.filesDir, "device-control").apply { mkdirs() }
        val socket = File(directory, "control.sock").apply { writeText("stale socket path") }
        assertEquals("Address already in use", server.start(context).assertFailure())
        assertEquals(false, socket.exists())
        assertEquals(1, app.closed)
    }

    @Test
    fun socketCloseFailureDoesNotReplaceTheOriginalBindingError() = withServer { server, context ->
        app.closeFailure = IOException("Close failed")
        assertEquals("Address already in use", server.start(context).assertFailure())
        assertEquals(1, app.closed)
    }

    private fun withServer(block: (DeviceSocketServer, Context) -> Unit) {
        val root = File(app.cacheDir, "socket-startup").apply { mkdirs() }
        val context = spyk(ContextWrapper(app)) {
            every { filesDir } returns root
        }
        val dispatcher = StandardTestDispatcher()
        fun socketDispatcher(): CoroutineDispatcher = dispatcher
        val container = koinApplication {
            androidContext(app)
            modules(sharedModule(), deviceModule(), module { singleOf(::socketDispatcher) })
        }
        try { block(DeviceSocketServer(container.koin.get(), dispatcher), context) }
        finally { container.close(); check(root.deleteRecursively()) }
    }

    class NativeApplication : Application() {
        val boundPaths = mutableListOf<String>()
        var bindFailure = IOException("Address already in use")
        var closeFailure: IOException? = null
        var closed = 0
    }

}
