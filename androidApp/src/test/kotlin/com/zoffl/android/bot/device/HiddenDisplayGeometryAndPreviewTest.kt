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
import com.zoffl.android.bot.gateway.device.HiddenDisplayController
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenPreviewEvent
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.PreviewFrameSink
import com.zoffl.android.bot.gateway.device.PreviewRenderOutcome
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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

    private fun withController(
        block: suspend TestScope.(HiddenDisplayController, (Long) -> Unit, MutableList<HiddenTakeoverEvent>) -> Unit,
    ) = withHiddenDisplayController(app, component, block)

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
}
