package com.zoffl.android.bot

import android.app.KeyguardManager
import android.app.UiAutomation
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.gateway.settings.CredentialKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runners.model.MultipleFailureException
import com.zoffl.android.bot.stateful.device.generation

@LargeTest
class UnlockRpcCancellationTest {
    @get:Rule val credential = DisposableScreenCredentialRule()

    @Test
    fun cancellingAnUnlockKeepsTheHelperUsable(): Unit = runBlocking {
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
            val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
            val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
            try {
                setup.disconnect().assertSuccess()
                connectTestAdb(port, automation).assertSuccess()
                coverage?.connected(connection.state.value.generation)
                testHiddenApps().displayGeometry(owner, DisplayPolicy.PhysicalAllowed).assertSuccess()
                coverage?.capture()
                val generation = connection.state.value.generation
                val sleepOutput = ParcelFileDescriptor.AutoCloseInputStream(
                    automation.executeShellCommand("input -d 0 keyevent 223")
                ).bufferedReader().use { it.readText() }
                assertTrue(sleepOutput, sleepOutput.isBlank())
                withTimeout(5_000) { while (power.isInteractive || !keyguard.isDeviceLocked) delay(10) }
                UiAutomation::class.java.getMethod("destroy").invoke(automation)
                coroutineScope {
                    val request = async(Dispatchers.IO) { testHiddenApps().unlockScreen(owner, DisplayPolicy.PhysicalAllowed, CredentialKind.Password, "unused") }
                    try {
                        withTimeout(5_000) {
                            while (!power.isInteractive) {
                                if (request.isCompleted) request.await().assertSuccess()
                                delay(10)
                            }
                        }
                        assertTrue(keyguard.isDeviceLocked)
                        assertTrue("The unlock must still be running when cancelled", request.isActive)
                        withTimeout(3_000) {
                            request.cancelAndJoin()
                            testHiddenApps().displayGeometry(owner, DisplayPolicy.PhysicalAllowed).assertSuccess()
                        }
                        assertTrue(request.isCancelled)
                        assertEquals(generation, connection.state.value.generation)
                        assertTrue(keyguard.isDeviceLocked)
                        coverage?.capture()
                    } finally {
                        withContext(NonCancellable) {
                            cleanup { withTimeout(3_000) { request.cancelAndJoin() } }
                        }
                    }
                }
            } catch (failure: Throwable) {
                failures.add(0, failure)
            } finally {
                withContext(NonCancellable) {
                    cleanup { testDeviceSocketGateway().release(socketRetention) }
                    cleanup { setup.disconnect().assertSuccess() }
                    cleanup { testDeviceControl().unregister(owner) }
                    cleanup { setup.start() }
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
