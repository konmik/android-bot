package com.zoffl.mybot

import android.app.KeyguardManager
import android.app.UiAutomation
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.settings.CredentialKind
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runners.model.MultipleFailureException

@LargeTest
class UnlockRpcCancellationTest {
    @get:Rule val credential = DisposableScreenCredentialRule()

    @Test
    fun cancellingAnUnlockReleasesTheTransportAndAllowsReconnection(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        if (Build.VERSION.SDK_INT >= 37) automation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        val power = app.getSystemService(PowerManager::class.java)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val setup = testAdbSetup()
        val connection = testAdbConnection()
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        val failures = mutableListOf<Throwable>()
        suspend fun cleanup(action: suspend () -> Unit) {
            try { action() } catch (failure: Throwable) { failures.add(failure) }
        }
        HiddenServerCoverage.create(app).use { coverage ->
            val context = coverage?.context ?: app
            val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
            try {
                setup.disconnect().assertSuccess()
                testDeviceSocketServer().directory().assertSuccess()
                connectTestAdb(port, automation).assertSuccess()
                coverage?.connected(connection.state.value.generation)
                testHiddenApps().command(owner, "ping").assertSuccess()
                coverage?.capture()
                val generation = connection.state.value.generation
                val sleepOutput = ParcelFileDescriptor.AutoCloseInputStream(
                    automation.executeShellCommand("input -d 0 keyevent 223")
                ).bufferedReader().use { it.readText() }
                assertTrue(sleepOutput, sleepOutput.isBlank())
                withTimeout(5_000) { while (power.isInteractive || !keyguard.isDeviceLocked) delay(10) }
                UiAutomation::class.java.getMethod("destroy").invoke(automation)
                coroutineScope {
                    val disconnected = async(start = CoroutineStart.UNDISPATCHED) { connection.state.first { it.generation > generation } }
                    val secret = "unused".toCharArray()
                    val request = async(Dispatchers.IO) { testHiddenApps().unlockScreen(owner, CredentialKind.Password, secret) }
                    try {
                        withTimeout(5_000) {
                            while (!power.isInteractive) {
                                if (request.isCompleted) request.await().assertSuccess()
                                delay(10)
                            }
                        }
                        assertTrue(keyguard.isDeviceLocked)
                        assertTrue("The unlock must still be running when cancelled", request.isActive)
                        request.cancel()
                        assertTrue("The cancelled unlock did not finish", withTimeoutOrNull(3_000) { request.join(); true } == true)
                        assertTrue(request.isCancelled)
                        val released = withTimeoutOrNull(3_000) { disconnected.await() }
                        assertTrue("The cancelled unlock did not invalidate the transport", released != null && released.generation > generation)
                    } finally {
                        withContext(NonCancellable) {
                            cleanup { setup.disconnect().assertSuccess() }
                            cleanup { withTimeout(3_000) { request.cancelAndJoin() } }
                            disconnected.cancelAndJoin()
                            secret.fill('\u0000')
                        }
                    }
                }
            } catch (failure: Throwable) {
                failures.add(0, failure)
            } finally {
                withContext(NonCancellable) {
                    cleanup { setup.disconnect().assertSuccess() }
                    cleanup {
                        setup.start(context)
                        withTimeout(12_000) { setup.connect(port).assertSuccess() }
                        coverage?.connected(connection.state.value.generation)
                        testHiddenApps().command(owner, "ping").assertSuccess()
                        assertTrue(keyguard.isDeviceLocked)
                        coverage?.capture()
                    }
                    cleanup { setup.disconnect().assertSuccess() }
                    cleanup { testDeviceControl().unregister(owner).join() }
                    cleanup { setup.start(app) }
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
