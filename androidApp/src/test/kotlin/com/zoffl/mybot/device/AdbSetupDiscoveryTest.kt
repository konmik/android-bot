package com.zoffl.mybot.device

import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.util.AtomicFile
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.zoffl.mybot.util.assertSuccess
import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbConnection

@RunWith(RobolectricTestRunner::class)
@Config(application = AdbSetupDiscoveryTest.NativeApplication::class, sdk = [37],
    shadows = [AdbDiscoveryTest.DiscoveryManager::class, AdbSetupDiscoveryTest.IdentityFileReads::class])
@OptIn(ExperimentalCoroutinesApi::class)
class AdbSetupDiscoveryTest {
    @Before fun ownDiscoveryCallbacksOnTheMainDispatcher() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun restoreMainDispatcher() { Dispatchers.resetMain() }

    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun damagedIdentityRetriesWithBoundedBackoffAndStopsWhenDiscoveryLosesItsEndpoint() = runTest {
        val directory = temporary.newFolder()
        val identity = File(directory, "adb-identity.p12").apply { writeText("damaged identity") }
        val app = RuntimeEnvironment.getApplication() as NativeApplication
        app.identityFile = identity
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
        }
        val manager = Shadow.extract<AdbDiscoveryTest.DiscoveryManager>(context.getSystemService(NsdManager::class.java))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val setup = AndroidAdbSetup(AdbConnection(AdbInputLeases(), dispatcher), dispatcher)
        setup.start(context)
        setup.enableAutoConnect().assertSuccess()
        try {
            runCurrent()
            val listener = checkNotNull(manager.listener)
            val endpoint = NsdServiceInfo().apply {
                serviceName = "local-phone"
                port = 1234
                hostAddresses = listOf(InetAddress.getByName("127.0.0.1"))
            }
            listener.onServiceFound(endpoint)
            val callback = manager.registrations.single()
            callback.onServiceUpdated(endpoint)
            runCurrent()
            assertEquals(1, app.reads)
            setup.enableAutoConnect().assertSuccess()
            runCurrent()
            assertSame(listener, manager.listener)
            for ((index, interval) in listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L).withIndex()) {
                advanceTimeBy(interval - 1)
                runCurrent()
                assertEquals(index + 1, app.reads)
                advanceTimeBy(1)
                runCurrent()
                assertEquals(index + 2, app.reads)
            }
            callback.onServiceLost()
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(8, app.reads)
            assertTrue(setup.state.value.enabled)
            assertFalse(manager.stopped)
            callback.onServiceUpdated(endpoint)
            runCurrent()
            assertEquals(9, app.reads)
            setup.disconnect().assertSuccess()
            runCurrent()
            assertTrue(manager.stopped)
            assertFalse(setup.state.value.enabled)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(9, app.reads)
            assertEquals("damaged identity", identity.readText())
        } finally { setup.disconnect().assertSuccess(); runCurrent() }
    }

    class NativeApplication : Application() {
        var identityFile: File? = null
        var reads = 0
    }

    @Implements(AtomicFile::class)
    class IdentityFileReads {
        @RealObject private lateinit var atomic: AtomicFile

        @Implementation
        fun openRead(): FileInputStream {
            val app = RuntimeEnvironment.getApplication() as NativeApplication
            if (atomic.baseFile == app.identityFile) app.reads++
            return Shadow.directlyOn(atomic, AtomicFile::class.java, "openRead")
        }
    }
}
