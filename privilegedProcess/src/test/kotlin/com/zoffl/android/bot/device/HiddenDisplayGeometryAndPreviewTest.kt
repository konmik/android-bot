package com.zoffl.android.bot.device

import android.content.ComponentName
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenPreviewProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.stateful.device.HiddenPreviewSession
import com.zoffl.android.bot.stateful.device.HiddenPreviewStatus
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34, 35, 37], application = HiddenDisplayNativeApplication::class)
class HiddenDisplayGeometryAndPreviewTest {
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

    @Before
    fun provideAnInstalledAppAndAnAuthorizedShellAssociation() = setupHiddenDisplayApp(app, component)

    private fun launchSpec() = hiddenDisplayLaunchSpec(component)

    private fun withSession(
        provider: HiddenPreviewProviderGateway? = null,
        block: suspend TestScope.(HiddenDisplaySession, HiddenPreviewSession, (Long) -> Unit, MutableList<HiddenTakeoverEvent>) -> Unit,
    ) = withHiddenDisplaySession(app, component, provider, block)

    @Test
    fun aHighResolutionMainDisplayCreatesABoundedVirtualDisplayWithScaledDensity() = withSession { session, _, _, _ ->
        shadowOf(displayManager.getDisplay(Display.DEFAULT_DISPLAY)).apply {
            setRealWidth(1080)
            setRealHeight(2424)
            setDensityDpi(420)
        }
        val defaultMetrics = DisplayMetrics().also { displayManager.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it) }
        assertEquals(1080, defaultMetrics.widthPixels)
        assertEquals(2424, defaultMetrics.heightPixels)
        assertEquals(420, defaultMetrics.densityDpi)

        val result = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertEquals(720, result.geometry.screenWidth)
        assertEquals(1616, result.geometry.screenHeight)

        val virtualMetrics = DisplayMetrics().also { displayManager.getDisplay(result.geometry.displayId).getRealMetrics(it) }
        assertEquals(720, virtualMetrics.widthPixels)
        assertEquals(1616, virtualMetrics.heightPixels)
        assertEquals(280, virtualMetrics.densityDpi)
    }

    @Test
    fun landscapeOddAndInvalidMainDisplayMetricsProduceExpectedVirtualDisplays() {
        val cases = listOf(
            Triple(2424, 1080, 420) to Triple(1616, 720, 280),
            Triple(1081, 2401, 420) to Triple(720, 1599, 280),
            Triple(720, 1600, 320) to Triple(720, 1600, 320),
            Triple(0, 0, 0) to Triple(720, 1280, DisplayMetrics.DENSITY_DEFAULT),
        )
        for ([input, expected] in cases) {
            withSession { session, _, _, _ ->
                shadowOf(displayManager.getDisplay(Display.DEFAULT_DISPLAY)).apply {
                    setRealWidth(input.first)
                    setRealHeight(input.second)
                    setDensityDpi(input.third)
                }
                val result = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
                assertEquals(expected.first, result.geometry.screenWidth)
                assertEquals(expected.second, result.geometry.screenHeight)
                val virtualMetrics = DisplayMetrics().also { displayManager.getDisplay(result.geometry.displayId).getRealMetrics(it) }
                assertEquals(expected.first, virtualMetrics.widthPixels)
                assertEquals(expected.second, virtualMetrics.heightPixels)
                assertEquals(expected.third, virtualMetrics.densityDpi)
            }
        }
    }

    @Test
    fun aSmallMainDisplayKeepsVirtualDisplaySizeAndDensityUnchanged() = withSession { session, _, _, _ ->
        val defaultMetrics = DisplayMetrics().also { displayManager.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it) }
        assertTrue(minOf(defaultMetrics.widthPixels, defaultMetrics.heightPixels) <= 720)

        val result = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        assertEquals(defaultMetrics.widthPixels, result.geometry.screenWidth)
        assertEquals(defaultMetrics.heightPixels, result.geometry.screenHeight)

        val virtualMetrics = DisplayMetrics().also { displayManager.getDisplay(result.geometry.displayId).getRealMetrics(it) }
        assertEquals(defaultMetrics.widthPixels, virtualMetrics.widthPixels)
        assertEquals(defaultMetrics.heightPixels, virtualMetrics.heightPixels)
        assertEquals(defaultMetrics.densityDpi, virtualMetrics.densityDpi)
    }

    @Test
    fun virtualInputMatchesDimensionsAndRotationRegardlessOfExpectedDisplayId() = withSession { session, _, _, _ ->
        val launch = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
        val expected = HiddenDisplayGeometry(0, launch.geometry.rotation, launch.geometry.screenWidth, launch.geometry.screenHeight)
        val resolved = session.resolveDisplayForInput("first", launch.generation, true, expectedGeometry = expected).assertSuccess()
        assertEquals(launch.geometry.displayId, resolved.displayId)
        assertTrue(resolved.isVirtual)

        val stale = expected.copy(screenWidth = launch.geometry.screenWidth + 1)
        assertEquals(
            "stale_screenshot",
            session.resolveDisplayForInput("first", launch.generation, true, expectedGeometry = stale).assertFailure().code,
        )
    }

    @Test
    fun previewStaysInactiveWhenNoVirtualDisplayIsActive() = withSession { _, preview, _, _ ->
        preview.setEnabled(true, "com.example").assertSuccess()
        runCurrent()
        assertEquals(HiddenPreviewStatus.Inactive, preview.state.value)
        preview.setEnabled(false, "com.example").assertSuccess()
        runCurrent()
        preview.setEnabled(true, "com.example").assertSuccess()
        runCurrent()
        assertEquals(HiddenPreviewStatus.Inactive, preview.state.value)
    }

    @Test
    fun previewOpenFailurePropagatesError() {
        val provider = mockk<HiddenPreviewProviderGateway>(relaxed = true) {
            coEvery { open(any()) } returns Result.Failure(DeviceError("adb_failed", "open failed"))
        }
        withSession(provider) { _, preview, _, _ ->
            assertEquals("adb_failed", preview.setEnabled(true, "com.example").assertFailure().code)
        }
    }

    @Test
    @Config(sdk = [37])
    fun previewRendersFramesToSurfaceUpdatesStopsWhenClearedAndReportsInactiveOnDestroy() {
        var drawnFrames = 0
        val provider = mockk<HiddenPreviewProviderGateway> {
            coEvery { open(any()) } returns Result.Success(Unit)
            coEvery { sendBuffer(any()) } answers {
                drawnFrames += 1
                Result.Success(true)
            }
            coEvery { close() } just Runs
        }
        withSession(provider) { session, preview, advanceBy, _ ->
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
                every { setOnImageAvailableListener(any(), any()) } answers { listener = firstArg() }
                every { acquireLatestImage() } answers { nextImage.also { nextImage = null } }
                every { close() } just Runs
            }
            mockkStatic(ImageReader::class)
            try {
                every { ImageReader.newInstance(any(), any(), any(), any(), any()) } returns reader
                val launched = session.launchOnVirtualDisplay("first", launchSpec()).assertSuccess()
                preview.setEnabled(true, "com.example").assertSuccess()
                runCurrent()
                assertEquals(HiddenPreviewStatus.Inactive, preview.state.value)

                nextImage = mockRgbaImage(launched.geometry.screenWidth, launched.geometry.screenHeight, 255, 255, 255)
                listener?.onImageAvailable(reader)
                runCurrent()
                assertEquals(
                    HiddenPreviewStatus.Active(launched.geometry.screenWidth, launched.geometry.screenHeight),
                    preview.state.value,
                )
                assertEquals(1, drawnFrames)

                val captured = session.captureDisplay("first", launched.generation, true).assertSuccess()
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

                val paddedCapture = session.captureDisplay("first", launched.generation, true).assertSuccess()
                val paddedBytes = Base64.decode(paddedCapture.pngBase64, Base64.NO_WRAP)
                val paddedBitmap = BitmapFactory.decodeByteArray(paddedBytes, 0, paddedBytes.size)
                assertNotNull(paddedBitmap)
                try {
                    assertEquals(launched.geometry.screenWidth, paddedBitmap.width)
                    assertEquals(launched.geometry.screenHeight, paddedBitmap.height)
                    assertEquals(Color.WHITE, paddedBitmap.getPixel(0, 0))
                    assertEquals(Color.WHITE, paddedBitmap.getPixel(0, 1))
                    assertEquals(Color.WHITE, paddedBitmap.getPixel(paddedBitmap.width - 1, paddedBitmap.height - 1))
                } finally {
                    paddedBitmap.recycle()
                }

                preview.setEnabled(false, "com.example").assertSuccess()
                runCurrent()
                assertEquals(HiddenPreviewStatus.Disabled, preview.state.value)
                nextImage = mockRgbaImage(launched.geometry.screenWidth, launched.geometry.screenHeight, 0, 255, 0)
                listener?.onImageAvailable(reader)
                runCurrent()
                assertEquals(2, drawnFrames)

                preview.setEnabled(true, "com.example").assertSuccess()
                runCurrent()
                assertEquals(3, drawnFrames)
                assertEquals(
                    HiddenPreviewStatus.Active(launched.geometry.screenWidth, launched.geometry.screenHeight),
                    preview.state.value,
                )

                session.releaseOwner("first")
                runCurrent()
                assertEquals(
                    HiddenPreviewStatus.Active(launched.geometry.screenWidth, launched.geometry.screenHeight),
                    preview.state.value,
                )
                preview.setEnabled(true, "com.example").assertSuccess()
                runCurrent()
                assertEquals(4, drawnFrames)
                assertEquals(
                    HiddenPreviewStatus.Active(launched.geometry.screenWidth, launched.geometry.screenHeight),
                    preview.state.value,
                )

                advanceBy(60_000)
                runCurrent()
                assertEquals(HiddenPreviewStatus.Inactive, preview.state.value)
            } finally {
                unmockkStatic(ImageReader::class)
                displaySurface.release()
                surfaceTexture.release()
            }
        }
    }
}
