package com.zoffl.mybot

import com.zoffl.mybot.stateful.readiness.Readiness
import kotlin.IgnorableReturnValue

import com.zoffl.mybot.util.assertSuccess

import org.koin.mp.KoinPlatform

import android.app.KeyguardManager
import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import android.os.Build

class DisposableScreenCredentialRule : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            assumeTrue(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk_gphone"))
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val app = instrumentation.targetContext
            fun automation() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            val keyguard = app.getSystemService(KeyguardManager::class.java)
            assumeTrue(!keyguard.isDeviceSecure)
            val credentials = KoinPlatform.getKoin().get<ScreenCredentials>()
            val status = runBlocking { credentials.initialize(); credentials.state.value }
            assumeTrue(status == Readiness.NotSetUp)
            var primaryFailure: Throwable? = null
            var cleanupFailure: Throwable? = null

            fun cleanup(action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    cleanupFailure?.addSuppressed(error) ?: run { cleanupFailure = error }
                }
            }

            try {
                val configured = shell(automation(), "locksettings set-pin $pin")
                check(configured.contains("set to") && keyguard.isDeviceSecure) { "Could not configure the emulator screen credential." }
                runBlocking { ScreenCredentialDraft(CredentialKind.Pin, pin.toCharArray()).use { credentials.save(it).assertSuccess() } }
                base.evaluate()
            } catch (error: Throwable) {
                primaryFailure = error
                throw error
            } finally {
                cleanup { runBlocking { credentials.remove().assertSuccess() } }
                if (keyguard.isDeviceSecure) cleanup {
                    val result = shell(automation(), "locksettings clear --old $pin")
                    check(result.contains("cleared") && !keyguard.isDeviceSecure)
                }
                cleanup { shell(automation(), "input -d 0 keyevent 224") }
                cleanup { shell(automation(), "wm dismiss-keyguard") }
                cleanupFailure?.let { failure ->
                    primaryFailure?.addSuppressed(failure) ?: throw failure
                }
            }
        }
    }

    @IgnorableReturnValue
    private fun shell(automation: UiAutomation, command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private companion object {
        const val pin = "8274"
    }
}
