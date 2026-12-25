package com.zoffl.android.bot

import android.app.UiAutomation
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.AdbPreviewEvent
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import com.zoffl.android.bot.stateful.device.generation

@LargeTest
class HiddenServerProtocolTest {
    @get:Rule
    val helperCoverage = HiddenHelperCoverageRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val owners = mutableListOf<String>()

    @Before
    fun connectHelper(): Unit = runBlocking {
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        if (Build.VERSION.SDK_INT >= 37) {
            automation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        }
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        helperCoverage.connect(port, automation).assertSuccess()
    }

    @After
    fun releaseOwners(): Unit = runBlocking {
        for (owner in owners) testAdbTransport().clearTarget(owner).assertSuccess()
    }

    @Test
    fun ownersAndDisplayPoliciesAreValidatedWithoutChangingAnExistingPolicy(): Unit = runBlocking {
        for (owner in listOf("", "o".repeat(129))) {
            assertEquals("adb_failed", testAdbTransport().bindOwner(owner, DisplayPolicy.VirtualOnly).assertFailure().code)
        }
        val unregistered = UUID.randomUUID().toString()
        assertEquals("invalid_owner", testAdbTransport().displayGeometry(unregistered).assertFailure().code)
        val owner = bind(DisplayPolicy.VirtualOnly)
        testAdbTransport().bindOwner(owner, DisplayPolicy.VirtualOnly).assertSuccess()
        assertEquals("policy_denied", testAdbTransport().bindOwner(owner, DisplayPolicy.PhysicalAllowed).assertFailure().code)
        assertEquals("policy_denied", testAdbTransport().launchVisible(owner, IntentLaunchSpec()).assertFailure().code)
        assertEquals("policy_denied", testAdbTransport().press(owner, "home").assertFailure().code)
        assertEquals("hidden_target_required", testAdbTransport().capture(owner).assertFailure().code)
    }

    @Test
    fun invalidPhysicalRequestsAreRejectedBeforeAnyInputOrActivityLaunch(): Unit = runBlocking {
        val owner = bind(DisplayPolicy.PhysicalAllowed)
        val physicalDisplay = app.getSystemService(DisplayManager::class.java).getDisplay(0)
        val physicalState = physicalDisplay.state
        assertEquals("intent_failed", testAdbTransport().launchVisible(owner,
            IntentLaunchSpec(component = "not-a-component")).assertFailure().code)
        val geometry = testAdbTransport().displayGeometry(owner).assertSuccess()
        for (stale in listOf(
            geometry.copy(screenWidth = geometry.screenWidth + 1),
            geometry.copy(screenHeight = geometry.screenHeight + 1),
            geometry.copy(rotation = geometry.rotation + 1),
        )) {
            assertEquals("stale_screenshot", testAdbTransport().swipe(owner, "tap", Float.MAX_VALUE, 0f, 0f, 0f, 1, stale).assertFailure().code)
        }
        val width = geometry.screenWidth.toFloat()
        val height = geometry.screenHeight.toFloat()
        val invalidCoordinates = listOf(
            arrayOf(Float.MAX_VALUE, 0f, 0f, 0f),
            arrayOf(0f, Float.MAX_VALUE, 0f, 0f),
            arrayOf(0f, 0f, Float.MAX_VALUE, 0f),
            arrayOf(0f, 0f, 0f, Float.MAX_VALUE),
            arrayOf(-1f, 0f, 0f, 0f),
            arrayOf(0f, -1f, 0f, 0f),
            arrayOf(0f, 0f, -1f, 0f),
            arrayOf(0f, 0f, 0f, -1f),
            arrayOf(width, 0f, 0f, 0f),
            arrayOf(0f, height, 0f, 0f),
            arrayOf(0f, 0f, width, 0f),
            arrayOf(0f, 0f, 0f, height),
        )
        for (coords in invalidCoordinates) {
            assertEquals("invalid_arguments", testAdbTransport().swipe(owner, "tap", coords[0], coords[1], coords[2], coords[3], 1, geometry).assertFailure().code)
        }
        assertEquals("invalid_arguments", testAdbTransport().press(owner, "").assertFailure().code)
        testAdbTransport().displayGeometry(owner).assertSuccess()
        assertEquals(physicalState, physicalDisplay.state)
    }

    @Test
    fun virtualOnlyUnlockRequestsAreSanitizedAndLeaveThePhysicalDisplayUnchanged(): Unit = runBlocking {
        val owner = bind(DisplayPolicy.VirtualOnly)
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(0)
        val before = display.state
        val secret = "must-not-appear-in-the-response"
        val failure = testAdbTransport().unlockScreen(owner, CredentialKind.Pin, secret).assertFailure()
        assertEquals("screen_unlock_failed", failure.code)
        assertFalse(failure.toString().contains(secret))
        assertEquals(before, display.state)
        assertEquals("hidden_target_required", testAdbTransport().capture(owner).assertFailure().code)
    }

    @Test
    fun malformedPhysicalUnlockRequestsAreSanitizedAndLeaveTheHelperUsable(): Unit = runBlocking {
        val owner = bind(DisplayPolicy.PhysicalAllowed)
        val transport = testAdbTransport()
        val before = transport.displayGeometry(owner).assertSuccess()
        val secret = "must-not-appear-in-the-response"
        for (candidate in listOf("", secret)) {
            val failure = transport.unlockScreen(owner, CredentialKind.Pin, candidate).assertFailure()
            assertEquals("screen_unlock_failed", failure.code)
            assertFalse(failure.toString().contains(secret))
            assertEquals(before, transport.displayGeometry(owner).assertSuccess())
        }
    }

    @Test
    fun aMissingVisibleActivityReturnsIntentFailureAndLeavesTheHelperUsable(): Unit = runBlocking {
        val owner = bind(DisplayPolicy.PhysicalAllowed)
        val transport = testAdbTransport()
        val before = transport.displayGeometry(owner).assertSuccess()
        val failure = transport.launchVisible(owner, IntentLaunchSpec(
            component = "${app.packageName}/.MissingActivity",
        )).assertFailure()
        assertEquals("intent_failed", failure.code)
        assertEquals(before, transport.displayGeometry(owner).assertSuccess())
    }

    @Test
    fun anExpiredHiddenTargetCannotFallBackToThePhysicalDisplay(): Unit = runBlocking {
        val owner = bind(DisplayPolicy.PhysicalAllowed)
        val transport = testAdbTransport()
        val before = transport.displayGeometry(owner).assertSuccess()
        assertEquals(0, before.displayId)
        val error = transport.displayGeometry(owner, targetGeneration = 1).assertFailure()
        assertEquals("hidden_target_required", error.code)
        assertEquals(before, transport.displayGeometry(owner).assertSuccess())
    }

    @Test
    fun anOversizedUtf8RequestFailsLocallyAndLeavesTheConnectionUsable(): Unit = runBlocking {
        val owner = bind(DisplayPolicy.VirtualOnly)
        val connection = testAdbConnection()
        val transport = testAdbTransport()
        val before = connection.state.value
        val secret = "\u00e9".repeat(600_000)
        assertTrue(secret.length < 1_000_000)
        assertTrue(secret.toByteArray().size > 1_000_000)
        val error = transport.unlockScreen(owner, CredentialKind.Pin, secret).assertFailure()
        assertEquals("invalid_arguments", error.code)
        assertEquals(before, connection.state.value)
        transport.clearTarget(owner).assertSuccess()
        assertEquals(before, connection.state.value)
    }

    @Test
    fun cleanupForARetiredGenerationKeepsTheCurrentConnectionUsable(): Unit = runBlocking {
        val owner = bind(DisplayPolicy.VirtualOnly)
        val connection = testAdbConnection()
        val transport = testAdbTransport()
        val current = connection.state.value
        connection.disconnectTransport(expectedGeneration = current.generation - 1)
        assertEquals(current, connection.state.value)
        transport.clearTarget(owner).assertSuccess()
    }

    @Test
    fun connectingAgainReusesTheActiveHelper(): Unit = runBlocking {
        val owner = bind(DisplayPolicy.PhysicalAllowed)
        val connection = testAdbConnection()
        val transport = testAdbTransport()
        val before = connection.state.value
        val display = transport.displayGeometry(owner).assertSuccess()

        Socket().use { unlisteningEndpoint ->
            unlisteningEndpoint.bind(InetSocketAddress("127.0.0.1", 0))
            connection.connect(unlisteningEndpoint.localPort).assertSuccess()
        }

        assertEquals(before, connection.state.value)
        assertEquals(display, transport.displayGeometry(owner).assertSuccess())
    }

    @Test
    fun previewRpcEmitsInactiveWhenNoVirtualDisplayIsActive(): Unit = runBlocking {
        val transport = testAdbTransport()
        val previewSurface = testPreviewSurface()
        val generation = testAdbConnection().state.value.generation
        val surfaceTexture = SurfaceTexture(0)
        val surface = Surface(surfaceTexture)
        val nextEvent = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000L) { transport.previewEvents.first() }
        }
        try {
            previewSurface.attach(surface)
            transport.setPreviewEnabled(true).assertSuccess()
            assertEquals(AdbPreviewEvent.Inactive(generation), nextEvent.await())
        } finally {
            nextEvent.cancel()
            transport.setPreviewEnabled(false).assertSuccess()
            previewSurface.detach(surface)
            surface.release()
            surfaceTexture.release()
        }
    }

    @Test
    fun previewRpcStreamsHardwareFramesOntoAttachedSurfaceForActiveVirtualDisplay(): Unit = runBlocking {
        val transport = testAdbTransport()
        val previewSurface = testPreviewSurface()
        val generation = testAdbConnection().state.value.generation
        val owner = bind(DisplayPolicy.VirtualOnly)
        val launch = transport.launchHidden(
            owner,
            IntentLaunchSpec(component = "${instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity"),
        ).assertSuccess()
        val callbackThread = HandlerThread("preview-surface-test").apply { start() }
        val frameArrived = CompletableDeferred<Unit>()
        val surfaceTexture = SurfaceTexture(0).apply {
            setDefaultBufferSize(256, 512)
            setOnFrameAvailableListener({ frameArrived.complete(Unit) }, Handler(callbackThread.looper))
        }
        val surface = Surface(surfaceTexture)
        val nextActive = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(10_000L) { transport.previewEvents.filterIsInstance<AdbPreviewEvent.Active>().first() }
        }
        try {
            previewSurface.attach(surface)
            transport.setPreviewEnabled(true).assertSuccess()
            val active = nextActive.await()
            assertEquals(generation, active.connectionGeneration)
            assertEquals(launch.geometry.screenWidth, active.width)
            assertEquals(launch.geometry.screenHeight, active.height)
            withTimeout(10_000L) { frameArrived.await() }
        } finally {
            nextActive.cancel()
            transport.setPreviewEnabled(false).assertSuccess()
            previewSurface.detach(surface)
            surface.release()
            surfaceTexture.release()
            callbackThread.quitSafely()
        }
    }

    @Test
    fun alwaysOnVirtualScreenSurvivesDisconnectAndReconnectsToSameDisplay(): Unit = runBlocking {
        val transport = testAdbTransport()
        val connection = testAdbConnection()
        val previewSurface = testPreviewSurface()
        val owner = bind(DisplayPolicy.VirtualOnly)
        transport.setVirtualScreenAlwaysOn(true).assertSuccess()
        val launch = transport.launchHidden(
            owner,
            IntentLaunchSpec(component = "${instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity"),
        ).assertSuccess()
        val generationBefore = connection.state.value.generation
        val callbackThread = HandlerThread("preview-reconnect-test").apply { start() }
        val frameArrived = CompletableDeferred<Unit>()
        val surfaceTexture = SurfaceTexture(0).apply {
            setDefaultBufferSize(256, 512)
            setOnFrameAvailableListener({ frameArrived.complete(Unit) }, Handler(callbackThread.looper))
        }
        val surface = Surface(surfaceTexture)
        try {
            assertTrue(transport.disconnect(expectedGeneration = generationBefore))
            val reconnected = withTimeout(10_000L) {
                connection.state.first { it is AdbConnectionState.Connected && it.generation > generationBefore }
            }
            val generationAfter = reconnected.generation
            assertTrue(generationAfter > generationBefore)

            val nextActive = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(10_000L) { transport.previewEvents.filterIsInstance<AdbPreviewEvent.Active>().first() }
            }
            try {
                previewSurface.attach(surface)
                transport.setPreviewEnabled(true).assertSuccess()
                val active = nextActive.await()
                assertEquals(generationAfter, active.connectionGeneration)
                assertEquals(launch.geometry.screenWidth, active.width)
                assertEquals(launch.geometry.screenHeight, active.height)
                withTimeout(10_000L) { frameArrived.await() }
            } finally {
                nextActive.cancel()
                transport.setPreviewEnabled(false).assertSuccess()
            }

            val secondOwner = bind(DisplayPolicy.VirtualOnly)
            val relaunch = transport.launchHidden(
                secondOwner,
                IntentLaunchSpec(component = "${instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity"),
            ).assertSuccess()
            assertEquals(launch.geometry.displayId, relaunch.geometry.displayId)
        } finally {
            transport.setVirtualScreenAlwaysOn(false)
            previewSurface.detach(surface)
            surface.release()
            surfaceTexture.release()
            callbackThread.quitSafely()
        }
    }

    private suspend fun bind(policy: DisplayPolicy): String {
        val owner = UUID.randomUUID().toString()
        testAdbTransport().bindOwner(owner, policy).assertSuccess()
        owners.add(owner)
        return owner
    }
}
