package com.zoffl.mybot

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.device.AdbDiscovery
import com.zoffl.mybot.device.AdbSetup
import com.zoffl.mybot.device.AdbConnection
import com.zoffl.mybot.device.HiddenApps
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@androidx.test.filters.LargeTest
class AdbReconnectTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val helper = "com.zoffl.mybot.device.HiddenAppServer"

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
        if (android.os.Build.VERSION.SDK_INT >= 37)
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        AdbSetup.start(app)
        AdbSetup.disconnect()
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
            serviceName = "mybot-reconnect-${UUID.randomUUID()}"
            serviceType = "_adb-tls-connect._tcp."
            setPort(port)
        }
        manager.registerService(endpoint, NsdManager.PROTOCOL_DNS_SD, app.mainExecutor, listener)
        try {
            val service = withTimeout(10_000) { registered.await() }
            withTimeout(10_000) {
                AdbDiscovery.endpoints(app, endpoint.serviceType).first { endpoints ->
                    endpoints.any { it.identity == service.serviceName && it.port == port }
                }
            }
            supervisorScope {
                var authorized = false
                val connection = async(Dispatchers.IO) { AdbSetup.connect(port) }
                while (!connection.isCompleted) {
                    val root = instrumentation.uiAutomation.rootInActiveWindow
                    if (root?.packageName?.toString() == "com.android.systemui" &&
                        root.findAccessibilityNodeInfosByText("Allow USB debugging?").isNotEmpty()) {
                        root.findAccessibilityNodeInfosByText("Always allow from this computer")
                            .firstOrNull { it.isCheckable && !it.isChecked }
                            ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        val allow = root.findAccessibilityNodeInfosByText("Allow")
                            .firstOrNull { it.text?.toString() == "Allow" && it.isClickable }
                        if (allow?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) authorized = true
                    }
                    delay(100)
                }
                try {
                    connection.await()
                } catch (error: Exception) {
                    if (!authorized) throw error
                    AdbSetup.connect(port)
                }
            }
            assertTrue(AdbConnection.connected.value)
            val original = helperPids().single()
            val command = shell("cat /proc/$original/cmdline").split('\u0000')
            assertTrue(command.toString(), command.contains(helper))
            shell("kill $original")
            withTimeout(30_000) {
                while (!AdbConnection.connected.value || helperPids().none { it != original }) delay(100)
            }
            assertEquals(1, helperPids().size)
            assertTrue(AdbSetup.enabled.value)
        } finally {
            AdbSetup.disconnect()
            if (!unregistered.isCompleted) manager.unregisterService(listener)
            withTimeout(5_000) { unregistered.await() }
        }
    }
}
