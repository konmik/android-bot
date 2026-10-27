package com.zoffl.mybot

import org.koin.mp.KoinPlatform

import android.app.KeyguardManager
import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ScreenCredentialDraft
import com.zoffl.mybot.settings.ScreenCredentials
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

class DisposableScreenCredentialRule : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            assumeTrue(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk_gphone"))
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val app = instrumentation.targetContext
            val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            val keyguard = app.getSystemService(KeyguardManager::class.java)
            assumeTrue(!keyguard.isDeviceSecure)
            val credentials = KoinPlatform.getKoin().get<ScreenCredentials>()
            val status = runBlocking { withTimeout(5000) { credentials.status.first { it != CredentialStatus.Loading } } }
            assumeTrue(status == CredentialStatus.Missing)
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
                val configured = shell(automation, "locksettings set-pin $pin")
                check(configured.contains("set to") && keyguard.isDeviceSecure) { "Could not configure the emulator screen credential." }
                runBlocking { ScreenCredentialDraft(CredentialKind.Pin, pin.toCharArray()).use { credentials.save(it) } }
                base.evaluate()
            } catch (error: Throwable) {
                primaryFailure = error
                throw error
            } finally {
                cleanup { runBlocking { credentials.remove() } }
                if (keyguard.isDeviceSecure) cleanup {
                    val result = shell(automation, "locksettings clear --old $pin")
                    check(result.contains("cleared") && !keyguard.isDeviceSecure)
                }
                cleanup { shell(automation, "input -d 0 keyevent 224") }
                cleanup { shell(automation, "wm dismiss-keyguard") }
                cleanupFailure?.let { failure ->
                    primaryFailure?.addSuppressed(failure) ?: throw failure
                }
            }
        }
    }

    private fun shell(automation: UiAutomation, command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private companion object {
        const val pin = "8274"
    }
}
