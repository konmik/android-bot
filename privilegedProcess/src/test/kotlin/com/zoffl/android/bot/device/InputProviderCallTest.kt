package com.zoffl.android.bot.device

import android.app.Application
import android.content.AttributionSource
import android.content.pm.ProviderInfo
import android.hardware.HardwareBuffer
import android.os.Bundle
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.HiddenInputProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenPreviewProviderGateway
import com.zoffl.android.bot.gateway.device.InputRecoveryData
import com.zoffl.android.bot.gateway.device.InputSubmitResult
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.mockk
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = InputProviderCallTest.NativeApplication::class)
class InputProviderCallTest {
    @Before
    fun mockNativeServiceAccess() {
        mockNativeStatic("android.app.ActivityManager", "getService") { (RuntimeEnvironment.getApplication() as NativeApplication).manager }
    }

    @After
    fun releaseNativeServiceMocks() {
        unmockkStatic(Class.forName("android.app.ActivityManager").kotlin)
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication

    @Before
    fun useTheShellIdentity() { ShadowProcess.setUid(2000) }

    @Test
    fun successfulCallsForwardTheShellIdentityAndArgumentsAndReleaseTheirLease() = runTest {
        val gateway = HiddenInputProviderGateway(mockDispatchers(StandardTestDispatcher(testScheduler)))
        val response = Bundle().apply { putLong("generation", 19) }
        app.reply = Reply(value = response)
        assertEquals(19L, gateway.readInputSessionGeneration("com.example").assertSuccess())
        assertEquals(listOf("acquire", "call", "release"), app.events.map { it.name })
        val acquire = app.events[0].arguments
        val call = app.events[1].arguments
        val release = app.events[2].arguments
        assertEquals("com.example.adb-input", acquire[0])
        assertEquals(0, acquire[1])
        assertEquals(2000, (call[0] as AttributionSource).uid)
        assertEquals("com.android.shell", (call[0] as AttributionSource).packageName)
        assertEquals(listOf("com.example.adb-input", "generation", null), call.subList(1, 4))
        assertSame(acquire[2], release[1])
        assertEquals(listOf("com.example.adb-input", 0), listOf(release[0], release[2]))
    }

    @Test
    fun nullResponsesAndProviderFailuresStillReleaseTheirLease() = runTest {
        val gateway = HiddenInputProviderGateway(mockDispatchers(StandardTestDispatcher(testScheduler)))
        app.reply = Reply(value = null)
        assertNull(gateway.readRecovery("com.example").assertSuccess())
        assertEquals(listOf("acquire", "call", "release"), app.events.map { it.name })

        app.events.clear()
        app.reply = Reply(value = Bundle().apply { putString("previous", "a"); putString("enabled", "a:b") })
        assertEquals(InputRecoveryData("a", "a:b"), gateway.readRecovery("com.example").assertSuccess())

        for ([message, code] in listOf("input_timeout" to "input_timeout", "Keyboard is unavailable" to "adb_failed")) {
            app.events.clear()
            app.reply = Reply(value = Bundle().apply { putString("error", message) })
            val failure = gateway.querySession("com.example", 0, "pkg", "owner", "lease", -1L).assertFailure()
            assertEquals(code, failure.code)
            assertEquals(message, failure.message)
            assertEquals(listOf("acquire", "call", "release"), app.events.map { it.name })
        }

        app.events.clear()
        app.reply = Reply(value = Bundle().apply { putString("error", "stale_input") })
        assertEquals(
            InputSubmitResult.Stale,
            gateway.typeText("com.example", 0, "pkg", "owner", "lease", 0L, 1L, "hi").assertSuccess(),
        )
        assertEquals(
            InputSubmitResult.Stale,
            gateway.performEditorAction("com.example", 0, "pkg", "owner", "lease", 0L, 1L).assertSuccess(),
        )
    }

    @Test
    fun anUnavailableProviderDoesNotCreateALeaseToRelease() = runTest {
        val gateway = HiddenInputProviderGateway(mockDispatchers(StandardTestDispatcher(testScheduler)))
        app.reply = Reply(available = false)
        assertEquals("adb_failed", gateway.clearRecovery("com.example").assertFailure().code)
        assertEquals(listOf("acquire"), app.events.map { it.name })
    }

    @Test
    fun nativeFailuresAreReportedAndAcquiredLeasesAreAlwaysReleased() = runTest {
        val gateway = HiddenInputProviderGateway(mockDispatchers(StandardTestDispatcher(testScheduler)))
        for (phase in listOf("acquire", "call")) {
            app.events.clear()
            app.reply = Reply(failure = phase)
            val error = gateway.prepareRecovery("com.example", "a", "b").assertFailure()
            assertEquals("adb_failed", error.code)
            assertTrue(error.message.isNotBlank())
            assertEquals(
                if (phase == "acquire") listOf("acquire") else listOf("acquire", "call", "release"),
                app.events.map { it.name },
            )
        }
        app.events.clear()
        app.reply = Reply(failure = "release")
        gateway.clearRecovery("com.example").assertSuccess()
        assertEquals(listOf("acquire", "call", "release"), app.events.map { it.name })
    }

    @Test
    fun previewLifecycleOpensSendsBufferClosesIdempotentlyAndHandlesDisconnect() = runTest {
        val gateway = HiddenPreviewProviderGateway(mockDispatchers(StandardTestDispatcher(testScheduler)))
        val buffer = mockk<HardwareBuffer>(relaxed = true)
        app.reply = Reply(value = Bundle().apply { putBoolean("rendered", true) })
        gateway.open("com.example").assertSuccess()
        assertTrue(gateway.sendBuffer(buffer).assertSuccess())

        app.reply = Reply(value = Bundle().apply { putBoolean("rendered", false) })
        assertFalse(gateway.sendBuffer(buffer).assertSuccess())

        app.reply = Reply(failure = "call")
        assertEquals("adb_failed", gateway.sendBuffer(buffer).assertFailure().code)
        assertEquals("adb_failed", gateway.sendBuffer(buffer).assertFailure().code)

        gateway.close()
        gateway.close()
        assertEquals(1, app.events.count { it.name == "release" })
    }

    data class Reply(val available: Boolean = true, val value: Bundle? = Bundle(), val failure: String? = null)
    data class Event(val name: String, val arguments: List<Any?>)

    class NativeApplication : Application() {
        var reply = Reply()
        val events = mutableListOf<Event>()
        val manager: Any by lazy {
            val type = Class.forName("android.app.IActivityManager")
            mockNativeService(type, setOf("getContentProviderExternal", "removeContentProviderExternalAsUser")) { method, arguments ->
                val name = when (method.name) {
                    "getContentProviderExternal" -> "acquire"
                    "removeContentProviderExternalAsUser" -> "release"
                    else -> throw AssertionError("Unexpected manager operation ${method.name}")
                }
                events.add(Event(name, arguments.toList()))
                if (reply.failure == name) throw SecurityException("Native provider access denied")
                if (name == "release" || !reply.available) null else holder()
            }
        }

        private fun holder(): Any {
            val providerType = Class.forName("android.content.IContentProvider")
            val provider = mockNativeService(providerType, setOf("call")) { method, arguments ->
                assertEquals("call", method.name)
                events.add(Event("call", arguments.toList()))
                if (reply.failure == "call") throw SecurityException("Native provider call denied")
                reply.value
            }
            val type = Class.forName("android.app.ContentProviderHolder")
            return type.getConstructor(ProviderInfo::class.java).newInstance(ProviderInfo()).also {
                type.getField("provider").set(it, provider)
            }
        }
    }
}
