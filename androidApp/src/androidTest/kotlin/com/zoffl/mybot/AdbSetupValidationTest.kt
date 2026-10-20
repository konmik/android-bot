package com.zoffl.mybot

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.ui.adb.AdbSetupActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

class AdbSetupValidationTest {
    private val compose = createAndroidComposeRule<AdbSetupActivity>()
    private val disconnected = object : ExternalResource() {
        override fun before() {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
            app.getSharedPreferences("adb", Context.MODE_PRIVATE).edit().remove("port").commit()
            HiddenApps.start(app)
            runBlocking { HiddenApps.disconnect() }
        }

        override fun after() {
            runBlocking { HiddenApps.disconnect() }
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(disconnected).around(compose)

    @Test
    fun invalidPairingPortsShowAnErrorAndKeepTheCode() {
        compose.onNodeWithText("Disconnected").assertIsDisplayed()
        compose.onNodeWithText("Pairing code").performScrollTo().performTextReplacement("123456")
        for (port in listOf("", "port", "2147483648", "0", "-1", "65536")) {
            compose.onNodeWithText("Pairing port").performScrollTo().performTextReplacement(port)
            compose.onNodeWithText("Pair").performScrollTo().performClick()
            compose.onNodeWithText("Enter a valid pairing port.").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Pairing port").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(port))
            )
            compose.onNodeWithText("Pairing code").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("123456"))
            )
            compose.onNodeWithText("Pair").assertIsEnabled()
            compose.onNodeWithText("Disconnect").assertIsNotEnabled()
            assertFalse(HiddenApps.connected.value)
        }
    }

    @Test
    fun pairingRequiresExactlySixDigitsAndKeepsInvalidInput() {
        compose.onNodeWithText("Pairing port").performScrollTo().performTextReplacement("37001")
        for (code in listOf("", "12345", "1234567", "12345a", " 123456", "123456 ")) {
            compose.onNodeWithText("Pairing code").performScrollTo().performTextReplacement(code)
            compose.onNodeWithText("Pair").performScrollTo().performClick()
            compose.onNodeWithText("Enter the six-digit pairing code.").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Pairing code").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(code))
            )
            compose.onNodeWithText("Pair").assertIsEnabled()
            assertFalse(HiddenApps.connected.value)
        }
    }

    @Test
    fun setupDraftAndValidationSurviveActivityRecreation() {
        compose.onNodeWithText("Pairing port").performScrollTo().performTextReplacement("37001")
        compose.onNodeWithText("Pairing code").performScrollTo().performTextReplacement("123456 ")
        compose.onNodeWithText("Pair").performScrollTo().performClick()
        compose.onNodeWithText("Connection port").performScrollTo().performTextReplacement("37002")
        compose.activityRule.scenario.recreate()
        for ((label, value) in listOf("Pairing port" to "37001", "Pairing code" to "123456 ", "Connection port" to "37002")) {
            compose.onNodeWithText(label).performScrollTo().assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(value))
            )
        }
        compose.onNodeWithText("Enter the six-digit pairing code.").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun doneClosesSetupWithoutConnecting() {
        val activity = compose.activity
        compose.onNodeWithText("Done").performScrollTo().performClick()
        compose.waitUntil(5_000) { activity.isDestroyed }
        assertFalse(HiddenApps.connected.value)
    }

    @Test
    fun invalidConnectionPortsShowAnErrorAndAllowRetry() {
        for (port in listOf("", "port", "2147483648", "0", "-1", "65536")) {
            compose.onNodeWithText("Connection port").performScrollTo().performTextReplacement(port)
            compose.onNodeWithText("Connect").performScrollTo().performClick()
            compose.onNodeWithText("Enter a valid connection port.").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Connection port").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(port))
            )
            compose.onNodeWithText("Connect").assertIsEnabled()
            compose.onNodeWithText("Disconnect").assertIsNotEnabled()
            assertFalse(HiddenApps.connected.value)
        }
    }

}
