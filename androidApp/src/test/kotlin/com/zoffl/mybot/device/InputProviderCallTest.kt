package com.zoffl.mybot.device

import android.app.ActivityManager
import android.app.Application
import android.content.AttributionSource
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowProcess
import com.zoffl.mybot.gateway.device.callInputProvider

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = InputProviderCallTest.NativeApplication::class,
    shadows = [InputProviderCallTest.NativeManager::class])
class InputProviderCallTest {
    private val uri = Uri.parse("content://com.example.adb-input")
    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication

    @Before
    fun useTheShellIdentity() { ShadowProcess.setUid(2000) }

    @Test
    fun successfulCallsForwardTheShellIdentityAndArgumentsAndReleaseTheirLease() {
        val extras = Bundle().apply { putString("text", "A message") }
        val response = Bundle().apply { putLong("generation", 19) }
        app.reply = Reply(value = response)
        assertSame(response, callInputProvider(uri, "input", "target", extras).assertSuccess())
        assertEquals(listOf("acquire", "call", "release"), app.events.map { it.name })
        val acquire = app.events[0].arguments
        val call = app.events[1].arguments
        val release = app.events[2].arguments
        assertEquals("com.example.adb-input", acquire[0])
        assertEquals(0, acquire[1])
        assertEquals(2000, (call[0] as AttributionSource).uid)
        assertEquals("com.android.shell", (call[0] as AttributionSource).packageName)
        assertEquals(listOf("com.example.adb-input", "input", "target"), call.subList(1, 4))
        assertSame(extras, call[4])
        assertSame(acquire[2], release[1])
        assertEquals(listOf("com.example.adb-input", 0), listOf(release[0], release[2]))
    }

    @Test
    fun nullResponsesAndProviderFailuresStillReleaseTheirLease() {
        app.reply = Reply(value = null)
        assertNull(callInputProvider(uri, "generation", null, Bundle()).assertSuccess())
        assertEquals(listOf("acquire", "call", "release"), app.events.map { it.name })
        for ((message, code) in listOf("input_timeout" to "input_timeout", "Keyboard is unavailable" to "adb_failed")) {
            app.events.clear()
            app.reply = Reply(value = Bundle().apply { putString("error", message) })
            val failure = callInputProvider(uri, "input", null, Bundle()).assertFailure()
            assertEquals(code, failure.code)
            assertEquals(message, failure.message)
            assertEquals(listOf("acquire", "call", "release"), app.events.map { it.name })
        }
    }

    @Test
    fun anUnavailableProviderDoesNotCreateALeaseToRelease() {
        app.reply = Reply(available = false)
        assertEquals("adb_failed", callInputProvider(uri, "input", null, Bundle()).assertFailure().code)
        assertEquals(listOf("acquire"), app.events.map { it.name })
    }

    @Test
    fun nativeFailuresAreReportedAndAcquiredLeasesAreAlwaysReleased() {
        for (phase in listOf("acquire", "call", "release")) {
            app.events.clear()
            app.reply = Reply(failure = phase)
            val error = callInputProvider(uri, "input", null, Bundle()).assertFailure()
            assertEquals("adb_failed", error.code)
            assertTrue(error.message.isNotBlank())
            assertEquals(if (phase == "acquire") listOf("acquire") else listOf("acquire", "call", "release"),
                app.events.map { it.name })
        }
    }

    data class Reply(val available: Boolean = true, val value: Bundle? = Bundle(), val failure: String? = null)
    data class Event(val name: String, val arguments: List<Any?>)

    class NativeApplication : Application() {
        var reply = Reply()
        val events = mutableListOf<Event>()
        val manager: Any by lazy {
            val type = Class.forName("android.app.IActivityManager")
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, arguments ->
                val name = when (method.name) {
                    "getContentProviderExternal" -> "acquire"
                    "removeContentProviderExternalAsUser" -> "release"
                    else -> throw AssertionError("Unexpected manager operation ${method.name}")
                }
                events.add(Event(name, arguments?.toList().orEmpty()))
                if (reply.failure == name) throw SecurityException("Native provider access denied")
                if (name == "release" || !reply.available) null else holder()
            }
        }

        private fun holder(): Any {
            val providerType = Class.forName("android.content.IContentProvider")
            val provider = Proxy.newProxyInstance(providerType.classLoader, arrayOf(providerType)) { _, method, arguments ->
                assertEquals("call", method.name)
                events.add(Event("call", arguments?.toList().orEmpty()))
                if (reply.failure == "call") throw SecurityException("Native provider call denied")
                reply.value
            }
            val type = Class.forName("android.app.ContentProviderHolder")
            return type.getConstructor(ProviderInfo::class.java).newInstance(ProviderInfo()).also {
                type.getField("provider").set(it, provider)
            }
        }
    }

    @Implements(ActivityManager::class)
    class NativeManager {
        companion object {
            @JvmStatic
            @Implementation
            fun getService(): Any = (RuntimeEnvironment.getApplication() as NativeApplication).manager
        }
    }
}
