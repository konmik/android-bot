package com.zoffl.android.bot

import com.zoffl.android.bot.fixtures.mockDispatchers

import com.zoffl.android.bot.result.assertSuccess

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import androidx.test.filters.LargeTest
import android.os.Build
import com.zoffl.android.bot.stateful.device.generation

@LargeTest
class AdbReconnectTest {
    @get:Rule(order = 1)
    val helperCoverage = HiddenHelperCoverageRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val helper = "com.zoffl.android.bot.handler.device.HiddenAppServer"

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun helperPids(): List<Int> = shell("ps -A -o PID,ARGS").lineSequence().mapNotNull { line ->
        val fields = line.trim().split(Regex("\\s+"), limit = 2)
        fields.firstOrNull()?.toIntOrNull()?.takeIf {
            fields.size == 2 && fields[1].split(Regex("\\s+")).contains(helper)
        }
    }.toList()

    @Test
    fun helperExitReconnectsWithoutChangingTheWirelessPort() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        if (Build.VERSION.SDK_INT >= 37)
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        testAdbSetup().start()
        helperCoverage.disconnect().assertSuccess()
        val manager = app.getSystemService(NsdManager::class.java)
        val registered = CompletableDeferred<NsdServiceInfo>()
        val unregistered = CompletableDeferred<Unit>()
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) { registered.complete(info) }
            override fun onServiceUnregistered(info: NsdServiceInfo) { unregistered.complete(Unit) }
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                unregistered.complete(Unit)
                registered.completeExceptionally(IllegalStateException("Test endpoint registration failed ($code)."))
            }
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {
                unregistered.completeExceptionally(IllegalStateException("Test endpoint cleanup failed ($code)."))
            }
        }
        val endpoint = NsdServiceInfo().apply {
            serviceName = "com.zoffl.android.bot-reconnect-${UUID.randomUUID()}"
            serviceType = "_adb-tls-connect._tcp."
            setPort(port)
        }
        manager.registerService(endpoint, NsdManager.PROTOCOL_DNS_SD, app.mainExecutor, listener)
        try {
            val service = withTimeout(10_000) { registered.await() }
            withTimeout(10_000) {
                AdbDiscovery(app, mockDispatchers(Dispatchers.IO, Dispatchers.Main.immediate)).endpoints(endpoint.serviceType).first { endpoints ->
                    endpoints.assertSuccess().any { it.identity == service.serviceName && it.port == port }
                }
            }
            helperCoverage.connect(port, instrumentation.uiAutomation).assertSuccess()
            val originalConnection = testAdbConnection().state.value
            assertTrue(originalConnection is AdbConnectionState.Connected)
            val original = helperPids().single()
            val command = shell("cat /proc/$original/cmdline").split('\u0000')
            assertTrue(command.toString(), command.contains(helper))
            helperCoverage.captureBeforeExit()
            shell("kill $original")
            withTimeout(30_000) {
                testAdbConnection().state.first {
                    it is AdbConnectionState.Connected && it.generation > originalConnection.generation
                }
            }
            helperCoverage.attachAfterReconnect()
            val replacement = helperPids()
            assertEquals(1, replacement.size)
            assertTrue(replacement.single() != original)
            assertTrue(testAdbSetup().state.value.enabled)
        } finally {
            helperCoverage.disconnect().assertSuccess()
            if (!unregistered.isCompleted) manager.unregisterService(listener)
            withTimeout(5_000) { unregistered.await() }
        }
    }
}
