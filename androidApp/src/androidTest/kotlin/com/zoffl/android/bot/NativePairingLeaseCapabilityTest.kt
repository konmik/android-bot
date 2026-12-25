package com.zoffl.android.bot

import android.app.UiAutomation
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@LargeTest
class NativePairingLeaseCapabilityTest {
    @Test
    fun nativePairingBroadcastsReachTheInstrumentationAndTheLeaseRestoresTheDevice() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val classpath = listOf(instrumentation.targetContext.applicationInfo.sourceDir,
            instrumentation.context.applicationInfo.sourceDir).joinToString(":")
        assertFalse(classpath.any(Char::isWhitespace))
        val beforeEnvironment = nativeFixture(automation, classpath, "NativeAdbPairingServer", "environment")
        val beforeDevices = nativeFixture(automation, classpath, "NativeAdbFixture", "list")
        var primary: Throwable? = null
        try {
            withNativePairingServer(instrumentation.targetContext, automation, classpath) { endpoint ->
                assertTrue(endpoint.code.matches(Regex("[0-9]{6}")))
                assertTrue(endpoint.pairingPort in 1..65535)
                assertTrue(endpoint.connectionPort in 1..65535)
                assertTrue(endpoint.pairingPort != endpoint.connectionPort)
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                val afterDevices = nativeFixture(automation, classpath, "NativeAdbFixture", "list")
                val afterEnvironment = nativeFixture(automation, classpath, "NativeAdbPairingServer", "environment")
                assertEquals(beforeDevices.getJSONArray("fingerprints").toString(),
                    afterDevices.getJSONArray("fingerprints").toString())
                val beforeGlobals = beforeEnvironment.getJSONObject("globals")
                val afterGlobals = afterEnvironment.getJSONObject("globals")
                for (key in listOf("development_settings_enabled", "adb_wifi_enabled", "adb_enabled")) {
                    assertEquals(key, beforeGlobals.get(key), afterGlobals.get(key))
                }
                if (beforeGlobals.optString("adb_wifi_enabled") != "1") {
                    assertEquals(0, afterEnvironment.getInt("connectionPort"))
                }
            } catch (failure: Throwable) {
                if (primary == null) throw failure
                primary.addSuppressed(failure)
            }
        }
    }
}

private suspend fun nativeFixture(
    automation: UiAutomation,
    classpath: String,
    entry: String,
    command: String,
): JSONObject = withContext(Dispatchers.IO) {
    nativeFixtureResponse(automation, "env CLASSPATH=$classpath app_process / com.zoffl.android.bot.fixture.$entry $command").also {
        assertFalse(it.toString(), it.has("error"))
        assertEquals(it.toString(), 2000, it.getInt("uid"))
    }
}
