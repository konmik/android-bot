package com.zoffl.mybot.device

import android.app.ActivityManager
import android.app.Application
import android.companion.CompanionDeviceManager
import android.companion.virtual.VirtualDeviceManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.HiddenDisplayController
import com.zoffl.mybot.gateway.device.HiddenDisplayGeometry
import com.zoffl.mybot.gateway.device.HiddenPreviewEvent
import com.zoffl.mybot.gateway.device.HiddenShell
import com.zoffl.mybot.gateway.device.HiddenTakeoverEvent
import com.zoffl.mybot.gateway.device.HiddenTasks
import com.zoffl.mybot.gateway.device.IntentLaunchSpec
import com.zoffl.mybot.gateway.device.PreviewFrameSink
import com.zoffl.mybot.gateway.device.PreviewRenderOutcome
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkClass
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowProcess
import org.robolectric.shadows.ShadowServiceManager
import org.robolectric.shadows.ShadowSystemClock

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34, 35, 37], application = HiddenDisplayLifecycleTest.NativeApplication::class)
class HiddenDisplayLifecycleTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun mockNativeServiceAccess() {
            mockNativeStatic("android.app.ActivityTaskManager", "getService") {
                (RuntimeEnvironment.getApplication() as NativeApplication).service
            }
        }

        @JvmStatic
        @AfterClass
        fun releaseNativeServiceMocks() {
            unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
        }
    }

    @After
    fun releaseDisplayMock() {
        unmockkConstructor(VirtualDisplay::class)
        unmockkConstructor(VirtualDeviceManager::class)
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication
    private val component = ComponentName("com.example.hidden", "com.example.hidden.MainActivity")
    private val displayManager get() = app.getSystemService(DisplayManager::class.java)
    private val companions get() = shadowOf(app.getSystemService(CompanionDeviceManager::class.java))

    @Before
    fun provideAnInstalledAppAndAnAuthorizedShellAssociation() {
        ShadowProcess.setUid(2000)
        val intent = Intent(Intent.ACTION_MAIN).setComponent(component)
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = component.packageName; name = component.className }
        })
        companions.addAssociation(AssociationInfoBuilder.newBuilder().setId(9).setPackageName("com.android.shell")
            .setDeviceMacAddress("02:00:00:00:4d:42")
            .setDeviceProfile("android.app.role.COMPANION_DEVICE_APP_STREAMING").build())
    }

    @Test
    fun aLaunchOwnsARealDisplayAndSelectsItsAppTask() = withController { controller, _, _ ->
        val result = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertTrue(result.hidden)
        val described = controller.describeOwner("first", null, true).assertSuccess()
        assertEquals(result.geometry.displayId, described.geometry.displayId)
        assertEquals(41, result.taskId)
        assertNotNull(displayManager.getDisplay(result.geometry.displayId))
        controller.describeOwner("second", null, true).assertFailure()
    }

    @Test
    fun theSameOwnerReusesItsDisplayAndContinuesTheExistingTask() = withController { controller, _, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals(first.geometry.displayId, controller.describeOwner("first", first.generation, true).assertSuccess().geometry.displayId)
        val next = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertTrue(next.generation > first.generation)
        controller.describeOwner("first", first.generation, true).assertFailure()
        assertEquals(first.geometry.displayId, controller.describeOwner("first", next.generation, true).assertSuccess().geometry.displayId)
        assertEquals(first.geometry.displayId, controller.describeOwner("first", null, true).assertSuccess().geometry.displayId)
        assertTrue(app.launchIntents.first().flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0)
        assertEquals(0, app.launchIntents.last().flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    }

    @Test
    fun anotherOwnerCannotStealAnActiveDisplay() = withController { controller, _, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals("busy", controller.launchChecked("second", launchSpec()).assertFailure().code)
        assertEquals(first.geometry.displayId, controller.describeOwner("first", first.generation, true).assertSuccess().geometry.displayId)
        assertEquals(1, app.launchIntents.size)
        assertNotNull(displayManager.getDisplay(first.geometry.displayId))
    }

    @Test
    fun anIdleDisplayCanBeReusedWithoutBeingDestroyedByItsOldExpiry() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        val displayId = first.geometry.displayId
        controller.releaseOwner("first")
        controller.describeOwner("first", null, true).assertFailure()
        advanceBy(30_000)
        val second = controller.launchChecked("second", launchSpec()).assertSuccess()
        assertEquals(displayId, second.geometry.displayId)
        advanceBy(30_000)
        assertNotNull(displayManager.getDisplay(displayId))
        controller.releaseOwner("second")
        advanceBy(59_999)
        assertNotNull(displayManager.getDisplay(displayId))
        advanceBy(1)
        assertNull(displayManager.getDisplay(displayId))
    }

    @Test
    fun releasingAnUnknownOwnerKeepsTheActiveDisplay() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.releaseOwner("unknown")
        advanceBy(60_000)
        assertEquals(first.geometry.displayId, controller.describeOwner("first", first.generation, true).assertSuccess().geometry.displayId)
        assertNotNull(displayManager.getDisplay(first.geometry.displayId))
    }

    @Test
    fun closingTheControllerImmediatelyReleasesItsDisplay() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.releaseOwner("first")
        controller.close()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        advanceBy(60_000)
        controller.close()
        controller.describeOwner("first", null, true).assertFailure()
    }

    @Test
    fun movingTheAppToTheMainDisplayStopsControlAndNotifiesItsOwner() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        controller.monitor()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals(HiddenTakeoverEvent("first", first.generation), events.single())
    }

    @Test
    fun monitoringRecordsAdditionalTasksOnTheHiddenDisplay() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        val extra = ActivityManager.RunningTaskInfo().apply {
            taskId = 42
            javaClass.getField("displayId").setInt(this, first.geometry.displayId)
        }
        app.currentTasks = app.currentTasks + extra
        controller.monitor()
        assertTrue(events.isEmpty())
        extra.javaClass.getField("displayId").setInt(extra, 0)
        controller.monitor()
        assertEquals(HiddenTakeoverEvent("first", first.generation), events.single())
    }

    @Test
    fun losingAccessToTasksStopsControlAndReleasesTheDisplay() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.queryFailure = SecurityException("Task access revoked")
        controller.monitor()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals("first", events.single().owner)
    }

    @Test
    @Config(sdk = [37])
    fun nativeDisplayReleaseFailureStillStopsControlAndReportsTakeoverOnce() = withController { controller, _, events ->
        mockkConstructor(VirtualDisplay::class)
        every { anyConstructed<VirtualDisplay>().release() } answers {
            callOriginal()
            throw IllegalStateException("Display service failed after releasing the display")
        }
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        controller.monitor()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals("first", events.single().owner)
        controller.monitor()
        assertEquals(1, events.size)
    }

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
    fun anExpiredDisplayIsRecreatedForTheNextOwner() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        controller.releaseOwner("first")
        advanceBy(60_000)
        val second = controller.launchChecked("second", launchSpec()).assertSuccess()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        assertTrue(first.geometry.displayId != second.geometry.displayId)
        assertNotNull(displayManager.getDisplay(second.geometry.displayId))
    }

    @Test
    fun aLaunchReplacesATakenOverDisplayBeforeStartingTheNextApp() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        val replacement = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals(first.generation, events.single().generation)
        assertTrue(replacement.generation > events.single().generation)
        assertNull(displayManager.getDisplay(first.geometry.displayId))
        assertTrue(first.geometry.displayId != replacement.geometry.displayId)
        assertEquals("first", events.single().owner)
    }

    @Test
    fun takeoverWithoutCollectorsStillReleasesTheDisplay() = withController { controller, _, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        controller.monitor()
        controller.describeOwner("first", null, true).assertFailure()
        assertNull(displayManager.getDisplay(first.geometry.displayId))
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
    @Config(sdk = [37])
    fun failedInputOnAMovedTaskReportsTakeoverAndReleasesTheDisplay() = withController { controller, _, events ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        ShadowDisplayManager.removeDisplay(first.geometry.displayId)
        app.currentTasks.forEach { it.javaClass.getField("displayId").setInt(it, 0) }
        val reply = controller.resolveDisplayForInput("first", null, true, isTextInput = true).assertFailure()
        assertEquals("user_takeover", reply.code)
        controller.describeOwner("first", null, true).assertFailure()
        assertEquals("first", events.single().owner)
    }

    @Test
    fun aHighResolutionMainDisplayCreatesABoundedVirtualDisplayWithScaledDensity() = withController { controller, _, _ ->
        shadowOf(displayManager.getDisplay(Display.DEFAULT_DISPLAY)).apply {
            setRealWidth(1080)
            setRealHeight(2424)
            setDensityDpi(420)
        }
        val defaultMetrics = DisplayMetrics().also { displayManager.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it) }
        assertEquals(1080, defaultMetrics.widthPixels)
        assertEquals(2424, defaultMetrics.heightPixels)
        assertEquals(420, defaultMetrics.densityDpi)

        val result = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals(720, result.geometry.screenWidth)
        assertEquals(1616, result.geometry.screenHeight)

        val virtualMetrics = DisplayMetrics().also { displayManager.getDisplay(result.geometry.displayId).getRealMetrics(it) }
        assertEquals(720, virtualMetrics.widthPixels)
        assertEquals(1616, virtualMetrics.heightPixels)
        assertEquals(280, virtualMetrics.densityDpi)
    }

    @Test
    fun landscapeOddAndInvalidMainDisplayMetricsProduceExpectedVirtualDisplays() = withController { controller, _, _ ->
        val cases = listOf(
            Triple(2424, 1080, 420) to Triple(1616, 720, 280),
            Triple(1081, 2401, 420) to Triple(720, 1599, 280),
            Triple(720, 1600, 320) to Triple(720, 1600, 320),
            Triple(0, 0, 0) to Triple(720, 1280, DisplayMetrics.DENSITY_DEFAULT),
        )
        for ((input, expected) in cases) {
            shadowOf(displayManager.getDisplay(Display.DEFAULT_DISPLAY)).apply {
                setRealWidth(input.first)
                setRealHeight(input.second)
                setDensityDpi(input.third)
            }
            val result = controller.launchChecked("first", launchSpec()).assertSuccess()
            assertEquals(expected.first, result.geometry.screenWidth)
            assertEquals(expected.second, result.geometry.screenHeight)
            val virtualMetrics = DisplayMetrics().also { displayManager.getDisplay(result.geometry.displayId).getRealMetrics(it) }
            assertEquals(expected.first, virtualMetrics.widthPixels)
            assertEquals(expected.second, virtualMetrics.heightPixels)
            assertEquals(expected.third, virtualMetrics.densityDpi)
            controller.destroyPool()
        }
    }

    @Test
    fun aSmallMainDisplayKeepsVirtualDisplaySizeAndDensityUnchanged() = withController { controller, _, _ ->
        val defaultMetrics = DisplayMetrics().also { displayManager.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it) }
        assertTrue(minOf(defaultMetrics.widthPixels, defaultMetrics.heightPixels) <= 720)

        val result = controller.launchChecked("first", launchSpec()).assertSuccess()
        assertEquals(defaultMetrics.widthPixels, result.geometry.screenWidth)
        assertEquals(defaultMetrics.heightPixels, result.geometry.screenHeight)

        val virtualMetrics = DisplayMetrics().also { displayManager.getDisplay(result.geometry.displayId).getRealMetrics(it) }
        assertEquals(defaultMetrics.widthPixels, virtualMetrics.widthPixels)
        assertEquals(defaultMetrics.heightPixels, virtualMetrics.heightPixels)
        assertEquals(defaultMetrics.densityDpi, virtualMetrics.densityDpi)
    }

    @Test
    fun virtualInputMatchesDimensionsAndRotationRegardlessOfExpectedDisplayId() = withController { controller, _, _ ->
        val launch = controller.launchChecked("first", launchSpec()).assertSuccess()
        val expected = HiddenDisplayGeometry(0, launch.geometry.rotation, launch.geometry.screenWidth, launch.geometry.screenHeight)
        val resolved = controller.resolveDisplayForInput("first", launch.generation, true, expectedGeometry = expected).assertSuccess()
        assertEquals(launch.geometry.displayId, resolved.displayId)
        assertTrue(resolved.isVirtual)

        val stale = expected.copy(screenWidth = launch.geometry.screenWidth + 1)
        assertEquals(
            "stale_screenshot",
            controller.resolveDisplayForInput("first", launch.generation, true, expectedGeometry = stale).assertFailure().code,
        )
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

    @Test
    fun previewEmitsInactiveWhenNoVirtualDisplayIsActive() = withController { controller, _, _ ->
        val previews = mutableListOf<HiddenPreviewEvent>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.previewEvents.collect { previews += it }
        }
        val firstSink = mockk<PreviewFrameSink> {
            every { sendFrame(any()) } returns PreviewRenderOutcome.Rendered
            every { close() } just Runs
        }
        val secondSink = mockk<PreviewFrameSink> {
            every { sendFrame(any()) } returns PreviewRenderOutcome.Rendered
            every { close() } just Runs
        }
        try {
            controller.setPreviewSink(firstSink)
            runCurrent()
            assertEquals(listOf<HiddenPreviewEvent>(HiddenPreviewEvent.Inactive), previews)
            controller.setPreviewSink(null)
            runCurrent()
            controller.setPreviewSink(secondSink)
            runCurrent()
            assertEquals(listOf<HiddenPreviewEvent>(HiddenPreviewEvent.Inactive, HiddenPreviewEvent.Inactive), previews)
        } finally {
            job.cancel()
        }
    }

    @Test
    @Config(sdk = [37])
    fun previewRendersFramesToSurfaceUpdatesStopsWhenClearedAndReportsInactiveOnDestroy() = withController { controller, advanceBy, _ ->
        shadowOf(displayManager.getDisplay(Display.DEFAULT_DISPLAY)).apply {
            setRealWidth(160)
            setRealHeight(320)
            setDensityDpi(160)
        }
        var listener: ImageReader.OnImageAvailableListener? = null
        var nextImage: Image? = null
        val surfaceTexture = SurfaceTexture(0)
        val displaySurface = Surface(surfaceTexture)
        val reader = mockk<ImageReader> {
            every { this@mockk.surface } returns displaySurface
            every { setOnImageAvailableListener(any(), any()) } answers {
                listener = firstArg()
            }
            every { acquireLatestImage() } answers { nextImage.also { nextImage = null } }
            every { close() } just Runs
        }
        var drawnFrames = 0
        fun mockPreviewSink(): PreviewFrameSink = mockk {
            every { sendFrame(any()) } answers {
                drawnFrames += 1
                PreviewRenderOutcome.Rendered
            }
            every { close() } just Runs
        }
        val previews = mutableListOf<HiddenPreviewEvent>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.previewEvents.collect { previews += it }
        }
        mockkStatic(ImageReader::class)
        try {
            every { ImageReader.newInstance(any(), any(), any(), any(), any()) } returns reader
            val launched = controller.launchChecked("first", launchSpec()).assertSuccess()
            controller.setPreviewSink(mockPreviewSink())
            runCurrent()
            assertEquals(listOf<HiddenPreviewEvent>(HiddenPreviewEvent.Inactive), previews)

            nextImage = mockRgbaImage(launched.geometry.screenWidth, launched.geometry.screenHeight, 255, 255, 255)
            listener?.onImageAvailable(reader)
            runCurrent()
            assertEquals(
                HiddenPreviewEvent.Active(launched.geometry.screenWidth, launched.geometry.screenHeight),
                previews.last(),
            )
            assertEquals(1, drawnFrames)

            val captured = controller.capture("first", launched.generation, true).assertSuccess()
            val capturedBytes = Base64.decode(captured.pngBase64, Base64.NO_WRAP)
            val capturedBitmap = BitmapFactory.decodeByteArray(capturedBytes, 0, capturedBytes.size)
            assertNotNull(capturedBitmap)
            try {
                assertEquals(launched.geometry.screenWidth, capturedBitmap.width)
                assertEquals(launched.geometry.screenHeight, capturedBitmap.height)
                assertEquals(Color.WHITE, capturedBitmap.getPixel(0, 0))
            } finally {
                capturedBitmap.recycle()
            }

            nextImage = mockRgbaImage(launched.geometry.screenWidth, launched.geometry.screenHeight, 255, 255, 255, rowPaddingBytes = 16)
            listener?.onImageAvailable(reader)
            runCurrent()
            assertEquals(2, drawnFrames)
            assertEquals(2, previews.size)

            val paddedCapture = controller.capture("first", launched.generation, true).assertSuccess()
            val paddedBytes = Base64.decode(paddedCapture.pngBase64, Base64.NO_WRAP)
            val paddedBitmap = BitmapFactory.decodeByteArray(paddedBytes, 0, paddedBytes.size)
            assertNotNull(paddedBitmap)
            try {
                assertEquals(launched.geometry.screenWidth, paddedBitmap.width)
                assertEquals(launched.geometry.screenHeight, paddedBitmap.height)
                assertEquals(Color.WHITE, paddedBitmap.getPixel(0, 0))
                assertEquals(Color.WHITE, paddedBitmap.getPixel(0, 1))
                assertEquals(
                    Color.WHITE,
                    paddedBitmap.getPixel(paddedBitmap.width - 1, paddedBitmap.height - 1),
                )
            } finally {
                paddedBitmap.recycle()
            }

            val countBeforeClear = previews.size
            controller.setPreviewSink(null)
            runCurrent()
            nextImage = mockRgbaImage(launched.geometry.screenWidth, launched.geometry.screenHeight, 0, 255, 0)
            listener?.onImageAvailable(reader)
            runCurrent()
            assertEquals(2, drawnFrames)
            assertEquals(countBeforeClear, previews.size)

            controller.setPreviewSink(mockPreviewSink())
            runCurrent()
            assertEquals(3, drawnFrames)
            assertEquals(
                HiddenPreviewEvent.Active(launched.geometry.screenWidth, launched.geometry.screenHeight),
                previews.last(),
            )

            controller.releaseOwner("first")
            runCurrent()
            assertEquals(
                HiddenPreviewEvent.Active(launched.geometry.screenWidth, launched.geometry.screenHeight),
                previews.last(),
            )
            controller.setPreviewSink(mockPreviewSink())
            runCurrent()
            assertEquals(4, drawnFrames)
            assertEquals(
                HiddenPreviewEvent.Active(launched.geometry.screenWidth, launched.geometry.screenHeight),
                previews.last(),
            )

            advanceBy(60_000)
            runCurrent()
            assertEquals(HiddenPreviewEvent.Inactive, previews.last())
        } finally {
            job.cancel()
            unmockkStatic(ImageReader::class)
            displaySurface.release()
            surfaceTexture.release()
        }
    }

    @Test
    fun alwaysOnPreventsIdleExpiryUntilDisabledAndSurvivesReleaseCurrentOwner() = withController { controller, advanceBy, _ ->
        val first = controller.launchChecked("first", launchSpec()).assertSuccess()
        val displayId = first.geometry.displayId
        controller.setAlwaysOn(true)
        controller.releaseOwner("first")
        advanceBy(120_000)
        assertNotNull(displayManager.getDisplay(displayId))

        val second = controller.launchChecked("second", launchSpec()).assertSuccess()
        assertEquals(displayId, second.geometry.displayId)
        controller.releaseCurrentOwner()
        advanceBy(120_000)
        assertNotNull(displayManager.getDisplay(displayId))

        controller.setAlwaysOn(false)
        advanceBy(59_999)
        assertNotNull(displayManager.getDisplay(displayId))
        advanceBy(1)
        assertNull(displayManager.getDisplay(displayId))
    }

    private fun mockRgbaImage(width: Int, height: Int, red: Int, green: Int, blue: Int, rowPaddingBytes: Int = 0): Image {
        val rowStride = width * 4 + rowPaddingBytes
        val bytes = ByteArray(rowStride * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val offset = y * rowStride + x * 4
                bytes[offset] = red.toByte()
                bytes[offset + 1] = green.toByte()
                bytes[offset + 2] = blue.toByte()
                bytes[offset + 3] = 255.toByte()
            }
        }
        val buffer = ByteBuffer.wrap(bytes)
        val plane = mockk<Image.Plane> {
            every { this@mockk.buffer } returns buffer
            every { this@mockk.rowStride } returns rowStride
            every { pixelStride } returns 4
        }
        val hwBuffer = mockk<HardwareBuffer>(relaxed = true) {
            every { usage } returns HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
        }
        return mockk {
            every { this@mockk.width } returns width
            every { this@mockk.height } returns height
            every { timestamp } returns System.nanoTime() + 1_000_000L
            every { hardwareBuffer } returns hwBuffer
            every { planes } returns arrayOf(plane)
            every { close() } just Runs
        }
    }

    private fun launchSpec() = IntentLaunchSpec(action = Intent.ACTION_MAIN, component = component.flattenToString())

    private fun withController(
        block: suspend TestScope.(HiddenDisplayController, (Long) -> Unit, MutableList<HiddenTakeoverEvent>) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = mutableListOf<HiddenTakeoverEvent>()
        val shell = mockk<HiddenShell> {
            coEvery { command(*anyVararg()) } answers {
                val args = firstArg<Array<String>>()
                app.commands.add(args.toList())
                if (args[0] == "cmd") {
                    if (app.authorizeAssociation) companions.addAssociation(AssociationInfoBuilder.newBuilder().setId(10)
                        .setPackageName("com.android.shell").setDeviceMacAddress("02:00:00:00:4d:42")
                        .setDeviceProfile("android.app.role.COMPANION_DEVICE_APP_STREAMING").build())
                    app.associationError?.let { return@answers Result.Failure(it) }
                }
                if (args[0] == "am") {
                    app.launchException?.let { throw it }
                    app.launchError?.let { return@answers Result.Failure(it) }
                    app.launchIntents.add(Intent.parseUri(args[5], Intent.URI_INTENT_SCHEME))
                    val unrelated = if (app.includeUnrelatedTasks) listOf(ActivityManager.RunningTaskInfo().apply {
                        taskId = 39
                        javaClass.getField("displayId").setInt(this, 0)
                    }, ActivityManager.RunningTaskInfo().apply {
                        taskId = 40
                        javaClass.getField("displayId").setInt(this, args[4].toInt())
                    }, ActivityManager.RunningTaskInfo().apply {
                        taskId = 43
                        topActivity = ComponentName("com.example.other", "com.example.other.MainActivity")
                        javaClass.getField("displayId").setInt(this, args[4].toInt())
                    }) else emptyList()
                    app.currentTasks = unrelated + ActivityManager.RunningTaskInfo().apply {
                        taskId = 41
                        topActivity = component
                        javaClass.getField("displayId").setInt(this, args[4].toInt())
                    }
                }
                Result.Success("")
            }
        }
        HiddenDisplayController(
            app, HiddenTasks.create(dispatcher).assertSuccess(), Handler(Looper.getMainLooper()),
            "com.example/.InputMethod", shell, dispatcher,
        ).use { controller ->
            val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                controller.takeovers.collect { events += it }
            }
            try {
                block(controller, { ms ->
                    ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
                    advanceTimeBy(ms)
                    runCurrent()
                }, events)
            } finally {
                job.cancel()
            }
        }
    }

    class NativeApplication : Application() {
        var currentTasks = emptyList<ActivityManager.RunningTaskInfo>()
        var queryFailure: RuntimeException? = null
        var removeDisplayOnQuery = false
        var includeUnrelatedTasks = false
        var launchError: DeviceError? = null
        var launchException: RuntimeException? = null
        var associationError: DeviceError? = null
        var authorizeAssociation = false
        val launchIntents = mutableListOf<Intent>()
        val commands = mutableListOf<List<String>>()
        val service: Any by lazy {
            val type = Class.forName("android.app.IActivityTaskManager")
            mockNativeService(type, setOf("getTasks")) { _, _ ->
                queryFailure?.let { throw it }
                if (removeDisplayOnQuery) {
                    removeDisplayOnQuery = false
                    currentTasks.map { it.javaClass.getField("displayId").getInt(it) }
                        .filter { it != 0 }.distinct().forEach(ShadowDisplayManager::removeDisplay)
                }
                currentTasks
            }
        }
    }
}
