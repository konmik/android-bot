package com.zoffl.android.bot.device

import android.companion.virtual.VirtualDeviceManager
import android.content.ComponentName
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.os.Build
import android.view.KeyEvent
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenPreviewProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenVirtualDisplayGateway
import com.zoffl.android.bot.gateway.device.VirtualKeyStep
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkConstructor
import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowServiceManager
import org.robolectric.shadows.ShadowVirtualKeyboard

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34, 35, 37], application = HiddenDisplayNativeApplication::class)
class HiddenVirtualDisplayKeyboardTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun mockNativeServiceAccess() = mockHiddenDisplayNativeService()

        @JvmStatic
        @AfterClass
        fun releaseNativeServiceMocks() = releaseHiddenDisplayNativeService()
    }

    private val app get() = RuntimeEnvironment.getApplication() as HiddenDisplayNativeApplication
    private val component = ComponentName("com.example.hidden", "com.example.hidden.MainActivity")

    @Before
    fun setupApp() = setupHiddenDisplayApp(app, component)

    @After
    fun releaseMocks() {
        releaseHiddenDisplayMocks()
        unmockkConstructor(VirtualDeviceManager::class)
    }

    @Test
    fun createsNonFocusStealingVirtualDisplayWithoutImeAndSendsAndClosesVirtualKeyboard() = runTest {
        val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
        val createDeviceMethod = VirtualDeviceManager::class.java.getMethod(
            "createVirtualDevice", Int::class.javaPrimitiveType, paramsClass,
        )
        val deviceClass = Class.forName($$"android.companion.virtual.VirtualDeviceManager$VirtualDevice")
        val createDisplayMethod = deviceClass.getMethod(
            "createVirtualDisplay", VirtualDisplayConfig::class.java, Executor::class.java, VirtualDisplay.Callback::class.java,
        )
        val createKeyboardMethod = deviceClass.getMethod(
            "createVirtualKeyboard", Class.forName("android.hardware.input.VirtualKeyboardConfig"),
        )
        var capturedParams: Any? = null
        var capturedConfig: VirtualDisplayConfig? = null
        val createdKeyboards = mutableListOf<Any>()
        mockkConstructor(VirtualDeviceManager::class)
        every { createDeviceMethod.invoke(anyConstructed<VirtualDeviceManager>(), any<Int>(), any(paramsClass.kotlin)) } answers {
            capturedParams = invocation.args[1]
            val device = callOriginal()!!
            mockkObject(device)
            every {
                createDisplayMethod.invoke(
                    device,
                    any<VirtualDisplayConfig>(),
                    matchNullable<Executor> { true },
                    matchNullable<VirtualDisplay.Callback> { true },
                )
            } answers {
                capturedConfig = invocation.args[0] as VirtualDisplayConfig
                callOriginal()
            }
            every { createKeyboardMethod.invoke(device, any(Class.forName("android.hardware.input.VirtualKeyboardConfig").kotlin)) } answers {
                callOriginal()!!.also(createdKeyboards::add)
            }
            device
        }

        val gateway = HiddenVirtualDisplayGateway(
            app,
            mockk<HiddenShell> { coEvery { run(*anyVararg()) } returns Result.Success("") },
            mockk<HiddenPreviewProviderGateway>(relaxed = true),
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        try {
            val displayId = gateway.ensureDisplay().assertSuccess()
            val flags = capturedConfig!!.flags
            assertTrue("Missing TRUSTED flag", flags and (1 shl 10) != 0)
            assertTrue("Missing OWN_FOCUS flag", flags and (1 shl 14) != 0)
            assertTrue("Missing STEAL_TOP_FOCUS_DISABLED flag", flags and (1 shl 16) != 0)
            if (Build.VERSION.SDK_INT >= 35) {
                assertNull(paramsClass.getMethod("getInputMethodComponent").invoke(capturedParams))
            }

            gateway.sendVirtualKeyEvents(
                displayId,
                listOf(
                    VirtualKeyStep(KeyEvent.KEYCODE_A, KeyEvent.ACTION_DOWN),
                    VirtualKeyStep(KeyEvent.KEYCODE_A, KeyEvent.ACTION_UP),
                ),
            ).assertSuccess()
            gateway.sendVirtualKeyEvents(
                displayId,
                listOf(VirtualKeyStep(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)),
            ).assertSuccess()

            assertEquals(1, createdKeyboards.size)
            val shadowKeyboard = Shadow.extract<ShadowVirtualKeyboard>(createdKeyboards.single())
            val keyCodeMethod = Class.forName("android.hardware.input.VirtualKeyEvent").getMethod("getKeyCode")
            val sentEvents = shadowKeyboard.javaClass.getMethod("getSentEvents").invoke(shadowKeyboard) as List<*>
            assertEquals(
                listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_ENTER),
                sentEvents.map { keyCodeMethod.invoke(it) as Int },
            )
            assertEquals("display_unavailable", gateway.sendVirtualKeyEvents(displayId + 99, emptyList()).assertFailure().code)

            gateway.destroyDisplay()
            assertTrue(shadowKeyboard.isClosed)
            assertEquals("display_unavailable", gateway.sendVirtualKeyEvents(displayId, emptyList()).assertFailure().code)
        } finally {
            gateway.close()
        }
    }

    @Test
    fun missingWindowManagerServiceFailsDisplayCreationWithoutLeakingDisplay() = runTest {
        ShadowServiceManager.setServiceAvailability("window", false)
        val previewProvider = mockk<HiddenPreviewProviderGateway>(relaxed = true) {
            coEvery { open(any()) } returns Result.Failure(DeviceError("adb_failed", "open failed"))
        }
        val gateway = HiddenVirtualDisplayGateway(
            app,
            mockk<HiddenShell> { coEvery { run(*anyVararg()) } returns Result.Success("") },
            previewProvider,
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        try {
            assertEquals("hidden_launch_failed", gateway.ensureDisplay().assertFailure().code)
            assertEquals("adb_failed", gateway.openPreview("com.example").assertFailure().code)
            gateway.close()
            assertEquals("adb_failed", gateway.openPreview("com.example").assertFailure().code)
        } finally {
            gateway.close()
        }
    }
}
