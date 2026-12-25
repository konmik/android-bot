package com.zoffl.android.bot.device

import android.companion.CompanionDeviceManager
import android.companion.virtual.VirtualDeviceManager
import android.content.ComponentName
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDisplayController
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockkClass
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AssociationInfoBuilder
import org.robolectric.shadows.ShadowServiceManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34, 35, 37], application = HiddenDisplayNativeApplication::class)
class HiddenDisplayLaunchFailureTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun mockNativeServiceAccess() = mockHiddenDisplayNativeService()

        @JvmStatic
        @AfterClass
        fun releaseNativeServiceMocks() = releaseHiddenDisplayNativeService()
    }

    @After
    fun releaseDisplayMock() = releaseHiddenDisplayMocks()

    private val app get() = RuntimeEnvironment.getApplication() as HiddenDisplayNativeApplication
    private val component = ComponentName("com.example.hidden", "com.example.hidden.MainActivity")
    private val displayManager get() = app.getSystemService(DisplayManager::class.java)
    private val companions get() = shadowOf(app.getSystemService(CompanionDeviceManager::class.java))

    @Before
    fun provideAnInstalledAppAndAnAuthorizedShellAssociation() = setupHiddenDisplayApp(app, component)

    private fun launchSpec() = hiddenDisplayLaunchSpec(component)

    private fun withController(
        block: suspend TestScope.(HiddenDisplayController, (Long) -> Unit, MutableList<HiddenTakeoverEvent>) -> Unit,
    ) = withHiddenDisplayController(app, component, block)

    @Test
    fun aRejectedNativeLaunchReleasesItsOwnerAndExpiresTheUnusedDisplay() = withController { controller, advanceBy, _ ->
        app.launchError = DeviceError("adb_failed", "Activity launch denied")
        assertEquals("hidden_launch_failed", controller.launchChecked("first", launchSpec()).assertFailure().code)
        controller.describeOwner("first", null, true).assertFailure()
        val display = displayManager.displays.single { it.displayId != 0 }
        advanceBy(60_000)
        assertNull(displayManager.getDisplay(display.displayId))
    }

    @Test
    fun aThrownNativeLaunchReleasesItsOwnerAndAllowsRetry() = withController { controller, advanceBy, _ ->
        for (exception in listOf(IllegalStateException("Activity service disconnected"), IllegalStateException())) {
            app.launchException = exception
            val failure = controller.launchChecked("first", launchSpec()).assertFailure()
            assertEquals("hidden_launch_failed", failure.code)
            assertEquals(exception.message ?: "Hidden app launch failed.", failure.message)
            controller.describeOwner("first", null, true).assertFailure()
            val display = displayManager.displays.single { it.displayId != 0 }
            advanceBy(60_000)
            assertNull(displayManager.getDisplay(display.displayId))
        }
        app.launchException = null
        controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.describeOwner("first", null, true).assertSuccess()
    }

    @Test
    fun aCompanionServiceFailureDoesNotAllocateADisplayAndAllowsRetry() = withController { controller, _, _ ->
        mockkObject(app) {
            for (exception in listOf(SecurityException("Companion service denied access"), SecurityException())) {
                every { app.getSystemService(Context.COMPANION_DEVICE_SERVICE) } throws exception
                val failure = controller.launchChecked("first", launchSpec()).assertFailure()
                assertEquals("hidden_launch_failed", failure.code)
                assertEquals(exception.message ?: "Hidden display creation failed.", failure.message)
                controller.describeOwner("first", null, true).assertFailure()
                assertEquals(listOf(0), displayManager.displays.map { it.displayId })
            }
        }
        controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.describeOwner("first", null, true).assertSuccess()
    }

    @Test
    fun aMissingVirtualDeviceServiceReturnsAnActionFailureWithoutAllocatingADisplay() = withController { controller, _, _ ->
        ShadowServiceManager.setServiceAvailability("virtualdevice", false)
        assertEquals("hidden_launch_failed", controller.launchChecked("first", launchSpec()).assertFailure().code)
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun anAbsentAssociationIsCreatedBeforeTheDisplay() = withController { controller, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        companions.addAssociation(AssociationInfoBuilder.newBuilder().setId(8).setPackageName("com.android.shell")
            .setDeviceMacAddress("02:00:00:00:00:01").build())
        app.authorizeAssociation = true
        controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.describeOwner("first", null, true).assertSuccess()
        assertTrue(app.commands.any { it.take(3) == listOf("cmd", "companiondevice", "associate") })
    }

    @Test
    fun failingToAuthorizeAnAssociationDoesNotAllocateADisplay() = withController { controller, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        assertEquals("hidden_launch_failed", controller.launchChecked("first", launchSpec()).assertFailure().code)
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun aRejectedAssociationCommandPreservesTheNativeFailure() = withController { controller, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        app.associationError = DeviceError("adb_failed", "Association denied")
        assertEquals(app.associationError, controller.launchChecked("first", launchSpec()).assertFailure())
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun aNullVirtualDisplayFailsClearsTheVirtualDeviceAndAllowsRetry() = withController { controller, _, _ ->
        val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
        val createDeviceMethod = VirtualDeviceManager::class.java.getMethod(
            "createVirtualDevice",
            Int::class.javaPrimitiveType,
            paramsClass,
        )
        val deviceClass = Class.forName($$"android.companion.virtual.VirtualDeviceManager$VirtualDevice")
        val createDisplayMethod = deviceClass.getMethod(
            "createVirtualDisplay",
            VirtualDisplayConfig::class.java,
            Executor::class.java,
            VirtualDisplay.Callback::class.java,
        )
        val closeMethod = deviceClass.getMethod("close")
        var deviceCreates = 0
        var closedFailingDevice = false
        val failingDevice = mockkClass(deviceClass.kotlin)
        every {
            createDisplayMethod.invoke(
                failingDevice,
                any<VirtualDisplayConfig>(),
                matchNullable<Executor> { true },
                matchNullable<VirtualDisplay.Callback> { true },
            )
        } returns null
        every { closeMethod.invoke(failingDevice) } answers {
            closedFailingDevice = true
            Unit
        }
        mockkConstructor(VirtualDeviceManager::class)
        every { createDeviceMethod.invoke(anyConstructed<VirtualDeviceManager>(), any<Int>(), any(paramsClass.kotlin)) } answers {
            deviceCreates += 1
            if (deviceCreates == 1) failingDevice else callOriginal()
        }
        val failure = controller.launchChecked("first", launchSpec()).assertFailure()
        assertEquals("hidden_launch_failed", failure.code)
        assertTrue(closedFailingDevice)
        assertEquals(1, deviceCreates)
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
        val retry = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals(2, deviceCreates)
        assertEquals(retry.geometry.displayId, controller.describeOwner("first", retry.generation, true).assertSuccess().geometry.displayId)
        assertEquals(listOf(0, retry.geometry.displayId), displayManager.displays.map { it.displayId })
    }

    @Test
    fun anInvalidCachedVirtualDeviceIsRecreatedOnTheSameLaunch() = withController { controller, advanceBy, _ ->
        val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
        val createDeviceMethod = VirtualDeviceManager::class.java.getMethod(
            "createVirtualDevice",
            Int::class.javaPrimitiveType,
            paramsClass,
        )
        val deviceClass = Class.forName($$"android.companion.virtual.VirtualDeviceManager$VirtualDevice")
        val createDisplayMethod = deviceClass.getMethod(
            "createVirtualDisplay",
            VirtualDisplayConfig::class.java,
            Executor::class.java,
            VirtualDisplay.Callback::class.java,
        )
        val closeMethod = deviceClass.getMethod("close")
        var deviceCreates = 0
        var firstDeviceInvalid = false
        var firstDeviceClosed = false
        var firstDevice: Any? = null
        mockkConstructor(VirtualDeviceManager::class)
        every { createDeviceMethod.invoke(anyConstructed<VirtualDeviceManager>(), any<Int>(), any(paramsClass.kotlin)) } answers {
            deviceCreates += 1
            val realDevice = callOriginal()!!
            if (deviceCreates == 1) {
                mockkObject(realDevice)
                every {
                    createDisplayMethod.invoke(
                        realDevice,
                        any<VirtualDisplayConfig>(),
                        matchNullable<Executor> { true },
                        matchNullable<VirtualDisplay.Callback> { true },
                    )
                } answers {
                    if (firstDeviceInvalid) throw SecurityException("Invalid virtual device")
                    callOriginal()
                }
                every { closeMethod.invoke(realDevice) } answers {
                    firstDeviceClosed = true
                    callOriginal()
                }
                firstDevice = realDevice
            }
            realDevice
        }
        try {
            val first = controller.launchChecked("first", launchSpec()).assertSuccess()
            controller.releaseOwner("first")
            advanceBy(60_000)
            assertNull(displayManager.getDisplay(first.geometry.displayId))
            firstDeviceInvalid = true
            val second = controller.launchChecked("second", launchSpec()).assertSuccess()
            assertTrue(firstDeviceClosed)
            assertEquals(2, deviceCreates)
            assertTrue(first.geometry.displayId != second.geometry.displayId)
            assertEquals(listOf(0, second.geometry.displayId), displayManager.displays.map { it.displayId })
            assertEquals(second.geometry.displayId, controller.describeOwner("second", second.generation, true).assertSuccess().geometry.displayId)
        } finally {
            firstDevice?.let { unmockkObject(it) }
        }
    }

    @Test
    fun aMissingApplicationDoesNotAllocateADisplay() = withController { controller, _, _ ->
        assertEquals("hidden_launch_failed", controller.launchChecked("first", IntentLaunchSpec(action = "com.missing.OPEN")).assertFailure().code)
        assertTrue(app.commands.isEmpty())
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun unrelatedAndIncompleteTasksDoNotReplaceTheSelectedAppTask() = withController { controller, _, _ ->
        app.includeUnrelatedTasks = true
        val value = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals(41, value.taskId)
    }

    @Test
    fun aTaskQueryFailureBeforeRelaunchPreservesTheExistingOwner() = withController { controller, _, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.queryFailure = SecurityException("Task access revoked")
        assertEquals("adb_failed", controller.launchChecked("first", launchSpec()).assertFailure().code)
        assertNotNull(displayManager.getDisplay(first.geometry.displayId))
        assertEquals(1, app.launchIntents.size)
        app.queryFailure = null
        val second = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals(first.geometry.displayId, second.geometry.displayId)
    }

    @Test
    fun aTaskQueryFailureAfterLaunchReleasesItsOwnerAndExpiresTheDisplay() = withController { controller, advanceBy, _ ->
        app.queryFailure = SecurityException("Task access revoked")
        assertEquals("adb_failed", controller.launchChecked("first", launchSpec()).assertFailure().code)
        controller.describeOwner("first", null, true).assertFailure()
        val display = displayManager.displays.single { it.displayId != 0 }
        advanceBy(60_000)
        assertNull(displayManager.getDisplay(display.displayId))
        app.queryFailure = null
        controller.launchChecked("second", launchSpec()).assertSuccess()
        controller.describeOwner("second", null, true).assertSuccess()
    }

    @Test
    fun aDisplayRemovedDuringLaunchCannotBeReportedAsReady() = withController { controller, advanceBy, _ ->
        app.removeDisplayOnQuery = true
        assertEquals("display_unavailable", controller.launchChecked("first", launchSpec()).assertFailure().code)
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
        advanceBy(60_000)
        controller.launchChecked("second", launchSpec()).assertSuccess()
        controller.describeOwner("second", null, true).assertSuccess()
    }

    @Test
    fun anAssociationWithADifferentProfileIsNotReusedForVirtualDisplay() = withController { controller, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        companions.addAssociation(AssociationInfoBuilder.newBuilder().setId(11).setPackageName("com.android.shell")
            .setDeviceMacAddress("02:00:00:00:4d:42")
            .setDeviceProfile("android.app.role.COMPANION_DEVICE_WATCH").build())
        app.authorizeAssociation = true
        controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.describeOwner("first", null, true).assertSuccess()
        assertTrue(app.commands.any {
            it == listOf(
                "cmd", "companiondevice", "associate", "0", "com.android.shell",
                "02:00:00:00:4d:42", "android.app.role.COMPANION_DEVICE_APP_STREAMING",
            )
        })
    }
}
