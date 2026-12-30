package com.zoffl.android.bot.device

import android.companion.CompanionDeviceManager
import android.companion.virtual.VirtualDeviceManager
import android.content.ComponentName
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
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

    private fun withSession(
        block: suspend TestScope.(HiddenDisplaySession, (Long) -> Unit, MutableList<HiddenTakeoverEvent>) -> Unit,
    ) = withHiddenDisplaySession(app, component) { session, _, advanceBy, events ->
        block(session, advanceBy, events)
    }

    @Test
    fun aRejectedNativeLaunchReleasesItsOwnerAndExpiresTheUnusedDisplay() = withSession { session, advanceBy, _ ->
        app.launchError = DeviceError("adb_failed", "Activity launch denied")
        assertEquals("hidden_launch_failed", session.launchOnVirtualDisplay("first", launchSpec()).assertFailure().code)
        session.describeDisplay("first", null, true).assertFailure()
        val display = displayManager.displays.single { it.displayId != 0 }
        advanceBy(60_000)
        assertNull(displayManager.getDisplay(display.displayId))
    }

    @Test
    fun aThrownNativeLaunchReleasesItsOwnerAndAllowsRetry() = withSession { session, advanceBy, _ ->
        for (exception in listOf(IllegalStateException("Activity service disconnected"), IllegalStateException())) {
            app.launchException = exception
            val failure = session.launchOnVirtualDisplay("first", launchSpec()).assertFailure()
            assertEquals("hidden_launch_failed", failure.code)
            assertEquals(exception.message ?: "Hidden app launch failed.", failure.message)
            session.describeDisplay("first", null, true).assertFailure()
            val display = displayManager.displays.single { it.displayId != 0 }
            advanceBy(60_000)
            assertNull(displayManager.getDisplay(display.displayId))
        }
        app.launchException = null
        session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        session.describeDisplay("first", null, true).assertSuccess()
    }

    @Test
    fun aCompanionServiceFailureDoesNotAllocateADisplayAndAllowsRetry() = withSession { session, _, _ ->
        mockkObject(app) {
            for (exception in listOf(SecurityException("Companion service denied access"), SecurityException())) {
                every { app.getSystemService(Context.COMPANION_DEVICE_SERVICE) } throws exception
                val failure = session.launchOnVirtualDisplay("first", launchSpec()).assertFailure()
                assertEquals("hidden_launch_failed", failure.code)
                assertEquals(exception.message ?: "Hidden display creation failed.", failure.message)
                session.describeDisplay("first", null, true).assertFailure()
                assertEquals(listOf(0), displayManager.displays.map { it.displayId })
            }
        }
        session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        session.describeDisplay("first", null, true).assertSuccess()
    }

    @Test
    fun aMissingVirtualDeviceServiceReturnsAnActionFailureWithoutAllocatingADisplay() = withSession { session, _, _ ->
        ShadowServiceManager.setServiceAvailability("virtualdevice", false)
        assertEquals("hidden_launch_failed", session.launchOnVirtualDisplay("first", launchSpec()).assertFailure().code)
        session.describeDisplay("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun anAbsentAssociationIsCreatedBeforeTheDisplay() = withSession { session, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        companions.addAssociation(
            AssociationInfoBuilder.newBuilder().setId(8).setPackageName("com.android.shell")
                .setDeviceMacAddress("02:00:00:00:00:01").build(),
        )
        app.authorizeAssociation = true
        session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        session.describeDisplay("first", null, true).assertSuccess()
        assertTrue(app.commands.any { it.take(3) == listOf("cmd", "companiondevice", "associate") })
    }

    @Test
    fun failingToAuthorizeAnAssociationDoesNotAllocateADisplay() = withSession { session, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        assertEquals("hidden_launch_failed", session.launchOnVirtualDisplay("first", launchSpec()).assertFailure().code)
        session.describeDisplay("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun aRejectedAssociationCommandPreservesTheNativeFailure() = withSession { session, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        app.associationError = DeviceError("adb_failed", "Association denied")
        assertEquals(app.associationError, session.launchOnVirtualDisplay("first", launchSpec()).assertFailure())
        session.describeDisplay("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun aNullVirtualDisplayFailsClearsTheVirtualDeviceAndAllowsRetry() = withSession { session, _, _ ->
        val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
        val createDeviceMethod = VirtualDeviceManager::class.java.getMethod(
            "createVirtualDevice", Int::class.javaPrimitiveType, paramsClass,
        )
        val deviceClass = Class.forName($$"android.companion.virtual.VirtualDeviceManager$VirtualDevice")
        val createDisplayMethod = deviceClass.getMethod(
            "createVirtualDisplay", VirtualDisplayConfig::class.java, Executor::class.java, VirtualDisplay.Callback::class.java,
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
        val failure = session.launchOnVirtualDisplay("first", launchSpec()).assertFailure()
        assertEquals("hidden_launch_failed", failure.code)
        assertTrue(closedFailingDevice)
        assertEquals(1, deviceCreates)
        session.describeDisplay("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
        val retry = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertEquals(2, deviceCreates)
        assertEquals(retry.geometry.displayId, session.describeDisplay("first", retry.generation, true).assertSuccess().geometry.displayId)
        assertEquals(listOf(0, retry.geometry.displayId), displayManager.displays.map { it.displayId })
    }

    @Test
    fun anInvalidCachedVirtualDeviceIsRecreatedOnTheSameLaunch() = withSession { session, advanceBy, _ ->
        val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
        val createDeviceMethod = VirtualDeviceManager::class.java.getMethod(
            "createVirtualDevice", Int::class.javaPrimitiveType, paramsClass,
        )
        val deviceClass = Class.forName($$"android.companion.virtual.VirtualDeviceManager$VirtualDevice")
        val createDisplayMethod = deviceClass.getMethod(
            "createVirtualDisplay", VirtualDisplayConfig::class.java, Executor::class.java, VirtualDisplay.Callback::class.java,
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
            val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
            session.releaseOwner("first")
            advanceBy(60_000)
            assertNull(displayManager.getDisplay(first.geometry.displayId))
            firstDeviceInvalid = true
            val second = session.launchOnVirtualDisplay("second", launchSpec()).assertSuccess()
            assertTrue(firstDeviceClosed)
            assertEquals(2, deviceCreates)
            assertTrue(first.geometry.displayId != second.geometry.displayId)
            assertEquals(listOf(0, second.geometry.displayId), displayManager.displays.map { it.displayId })
            assertEquals(second.geometry.displayId, session.describeDisplay("second", second.generation, true).assertSuccess().geometry.displayId)
        } finally {
            firstDevice?.let { unmockkObject(it) }
        }
    }

    @Test
    fun aMissingApplicationDoesNotAllocateADisplay() = withSession { session, _, _ ->
        assertEquals("hidden_launch_failed", session.launchOnVirtualDisplay("first", IntentLaunchSpec(action = "com.missing.OPEN")).assertFailure().code)
        assertTrue(app.commands.isEmpty())
        session.describeDisplay("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
    }

    @Test
    fun unrelatedAndIncompleteTasksDoNotReplaceTheSelectedAppTask() = withSession { session, _, _ ->
        app.includeUnrelatedTasks = true
        val value = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertEquals(41, value.taskId)
    }

    @Test
    fun aTaskQueryFailureBeforeRelaunchPreservesTheExistingOwner() = withSession { session, _, _ ->
        val first = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        app.queryFailure = SecurityException("Task access revoked")
        assertEquals("adb_failed", session.launchOnVirtualDisplay("first", launchSpec()).assertFailure().code)
        assertNotNull(displayManager.getDisplay(first.geometry.displayId))
        assertEquals(1, app.launchIntents.size)
        app.queryFailure = null
        val second = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertEquals(first.geometry.displayId, second.geometry.displayId)
    }

    @Test
    fun aTaskQueryFailureAfterLaunchReleasesItsOwnerAndExpiresTheDisplay() = withSession { session, advanceBy, _ ->
        app.queryFailure = SecurityException("Task access revoked")
        assertEquals("adb_failed", session.launchOnVirtualDisplay("first", launchSpec()).assertFailure().code)
        session.describeDisplay("first", null, true).assertFailure()
        val display = displayManager.displays.single { it.displayId != 0 }
        advanceBy(60_000)
        assertNull(displayManager.getDisplay(display.displayId))
        app.queryFailure = null
        session.launchOnVirtualDisplay("second", launchSpec()).assertSuccess()
        session.describeDisplay("second", null, true).assertSuccess()
    }

    @Test
    fun aDisplayRemovedDuringLaunchCannotBeReportedAsReady() = withSession { session, advanceBy, _ ->
        app.removeDisplayOnQuery = true
        assertEquals("display_unavailable", session.launchOnVirtualDisplay("first", launchSpec()).assertFailure().code)
        session.describeDisplay("first", null, true).assertFailure()
        assertEquals(listOf(0), displayManager.displays.map { it.displayId })
        advanceBy(60_000)
        session.launchOnVirtualDisplay("second", launchSpec()).assertSuccess()
        session.describeDisplay("second", null, true).assertSuccess()
    }

    @Test
    fun anAssociationWithADifferentProfileIsNotReusedForVirtualDisplay() = withSession { session, _, _ ->
        app.getSystemService(CompanionDeviceManager::class.java).disassociate(9)
        companions.addAssociation(
            AssociationInfoBuilder.newBuilder().setId(11).setPackageName("com.android.shell")
                .setDeviceMacAddress("02:00:00:00:4d:42")
                .setDeviceProfile("android.app.role.COMPANION_DEVICE_WATCH").build(),
        )
        app.authorizeAssociation = true
        session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        session.describeDisplay("first", null, true).assertSuccess()
        assertTrue(
            app.commands.any {
                it == listOf(
                    "cmd", "companiondevice", "associate", "0", "com.android.shell",
                    "02:00:00:00:4d:42", "android.app.role.COMPANION_DEVICE_APP_STREAMING",
                )
            },
        )
    }
}
