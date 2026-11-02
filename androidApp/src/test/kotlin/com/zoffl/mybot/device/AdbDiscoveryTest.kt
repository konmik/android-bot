package com.zoffl.mybot.device

import android.app.Application
import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.net.InetAddress
import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import com.zoffl.mybot.gateway.device.AdbDiscovery

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [AdbDiscoveryTest.DiscoveryManager::class])
@OptIn(ExperimentalCoroutinesApi::class)
class AdbDiscoveryTest {
    @Before fun ownDiscoveryCallbacksOnTheMainDispatcher() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun restoreMainDispatcher() { Dispatchers.resetMain() }

    @Test
    fun publishesOnlyLocalValidEndpointsAndRemovesLostServices() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val manager = manager(context)
        val results = mutableListOf<Result<List<AdbDiscovery.Endpoint>, String>>()
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery.endpoints(context, "_adb-tls-connect._tcp.").collect { results += it }
        }
        assertEquals(emptyList<AdbDiscovery.Endpoint>(), results.last().assertSuccess())
        val listener = checkNotNull(manager.listener)
        listener.onDiscoveryStarted("_adb-tls-connect._tcp.")
        listener.onServiceFound(service("phone", 1234, "127.0.0.1"))
        listener.onServiceFound(service("phone", 1234, "127.0.0.1"))
        assertEquals(1, manager.registrations.size)
        val callback = manager.registrations.single()
        callback.onServiceUpdated(service("phone", 1234, "127.0.0.1"))
        assertEquals(listOf(AdbDiscovery.Endpoint("phone", 1234)), results.last().assertSuccess())
        callback.onServiceUpdated(service("phone", 1234, "192.0.2.1"))
        assertEquals(emptyList<AdbDiscovery.Endpoint>(), results.last().assertSuccess())
        for (port in listOf(0, 65536)) {
            callback.onServiceUpdated(service("phone", port, "127.0.0.1"))
            assertEquals(emptyList<AdbDiscovery.Endpoint>(), results.last().assertSuccess())
        }
        callback.onServiceUpdated(service("phone", 4321, "127.0.0.1"))
        callback.onServiceLost()
        assertEquals(emptyList<AdbDiscovery.Endpoint>(), results.last().assertSuccess())
        callback.onServiceUpdated(service("phone", 4321, "127.0.0.1"))
        listener.onServiceLost(service("phone", 4321, "127.0.0.1"))
        assertEquals(emptyList<AdbDiscovery.Endpoint>(), results.last().assertSuccess())
        assertEquals(listOf(callback), manager.unregistered)
        callback.onServiceUpdated(service("phone", 4321, "127.0.0.1"))
        assertEquals(emptyList<AdbDiscovery.Endpoint>(), results.last().assertSuccess())
        collection.cancel()
        assertTrue(manager.stopped)
    }

    @Test
    fun ignoresRetiredCallbacksAndClosesAllRegistrationsOnCancellation() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val manager = manager(context)
        val results = mutableListOf<Result<List<AdbDiscovery.Endpoint>, String>>()
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery.endpoints(context, "connect").collect { results += it }
        }
        val listener = checkNotNull(manager.listener)
        val service = service("phone", 1234, "127.0.0.1")
        listener.onServiceFound(service)
        val retired = manager.registrations.single()
        retired.onServiceInfoCallbackRegistrationFailed(1)
        listener.onServiceFound(service)
        val active = manager.registrations.last()
        active.onServiceUpdated(service)
        retired.onServiceInfoCallbackRegistrationFailed(2)
        retired.onServiceUpdated(service("phone", 4321, "127.0.0.1"))
        retired.onServiceLost()
        assertEquals(listOf(AdbDiscovery.Endpoint("phone", 1234)), results.last().assertSuccess())
        active.onServiceInfoCallbackUnregistered()
        listener.onStopDiscoveryFailed("connect", 3)
        listener.onDiscoveryStopped("connect")
        collection.cancel()
        assertEquals(listOf(active), manager.unregistered)
        val before = results.toList()
        active.onServiceUpdated(service)
        active.onServiceLost()
        active.onServiceInfoCallbackRegistrationFailed(4)
        listener.onServiceFound(service("later", 4321, "127.0.0.1"))
        assertEquals(2, manager.registrations.size)
        assertEquals(before, results)
    }

    @Test
    fun discoveryFailureIsReturnedAndStopsTheSubscription() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val manager = manager(context)
        val results = mutableListOf<Result<List<AdbDiscovery.Endpoint>, String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery.endpoints(context, "connect").collect { results += it }
        }
        checkNotNull(manager.listener).onStartDiscoveryFailed("connect", 7)
        assertTrue(results.last().assertFailure().contains("7"))
        assertTrue(manager.stopped)
    }

    @Test
    fun registrationAndDiscoveryExceptionsAreReportedAndCleanupFailuresAreContained() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val manager = manager(context)
        val results = mutableListOf<Result<List<AdbDiscovery.Endpoint>, String>>()
        manager.registrationFailure = IllegalStateException("registration unavailable")
        manager.cleanupFailure = IllegalStateException("cleanup unavailable")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery.endpoints(context, "connect").collect { results += it }
        }
        checkNotNull(manager.listener).onServiceFound(service("phone", 1234, "127.0.0.1"))
        assertEquals("registration unavailable", results.last().assertFailure())
        assertTrue(manager.stopped)
        assertEquals(1, manager.unregistered.size)
        results.clear()
        manager.discoveryFailure = IllegalStateException("discovery unavailable")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery.endpoints(context, "connect").collect { results += it }
        }
        assertEquals("discovery unavailable", results.first().assertFailure())
    }

    private fun manager(context: Context): DiscoveryManager = Shadow.extract(context.getSystemService(NsdManager::class.java))

    private fun service(name: String, port: Int, address: String) = NsdServiceInfo().apply {
        serviceName = name
        this.port = port
        hostAddresses = listOf(InetAddress.getByName(address))
    }

    @Implements(NsdManager::class)
    class DiscoveryManager {
        var listener: NsdManager.DiscoveryListener? = null
        val registrations = mutableListOf<NsdManager.ServiceInfoCallback>()
        val unregistered = mutableListOf<NsdManager.ServiceInfoCallback>()
        var stopped = false
        var discoveryFailure: Exception? = null
        var registrationFailure: Exception? = null
        var cleanupFailure: Exception? = null

        @Implementation
        fun discoverServices(type: String, protocol: Int, network: Network?, executor: Executor, listener: NsdManager.DiscoveryListener) {
            this.listener = listener
            discoveryFailure?.let { throw it }
        }

        @Implementation
        fun registerServiceInfoCallback(service: NsdServiceInfo, executor: Executor, callback: NsdManager.ServiceInfoCallback) {
            registrations += callback
            registrationFailure?.let { throw it }
        }

        @Implementation
        fun unregisterServiceInfoCallback(callback: NsdManager.ServiceInfoCallback) {
            unregistered += callback
            cleanupFailure?.let { throw it }
        }

        @Implementation
        fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) {
            stopped = true
            cleanupFailure?.let { throw it }
        }
    }
}
