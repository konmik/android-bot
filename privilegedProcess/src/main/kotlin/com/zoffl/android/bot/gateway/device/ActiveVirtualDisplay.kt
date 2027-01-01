package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Display
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.runQuietly
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class VirtualDisplaySpec(val width: Int, val height: Int, val densityDpi: Int)

private const val DEFAULT_VIRTUAL_WIDTH = 720
private const val DEFAULT_VIRTUAL_HEIGHT = 1280
private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
private const val VIRTUAL_DISPLAY_FLAG_OWN_FOCUS = 1 shl 14
private const val VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED = 1 shl 16
private const val DISPLAY_IME_POLICY_HIDE = 2
private const val VIRTUAL_DISPLAY_NAME = "com.zoffl.android.bot.HiddenDisplay"

fun resolveVirtualDisplaySpec(defaultDisplay: Display): VirtualDisplaySpec {
    val metrics = DisplayMetrics().also(defaultDisplay::getRealMetrics)
    val sourceWidth = if (metrics.widthPixels > 0) metrics.widthPixels else DEFAULT_VIRTUAL_WIDTH
    val sourceHeight = if (metrics.heightPixels > 0) metrics.heightPixels else DEFAULT_VIRTUAL_HEIGHT
    val sourceDensity = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT
    val scale = hiddenScreenshotScale(sourceWidth, sourceHeight)
    return VirtualDisplaySpec(
        width = (sourceWidth * scale).roundToInt(),
        height = (sourceHeight * scale).roundToInt(),
        densityDpi = (sourceDensity * scale).roundToInt().coerceAtLeast(1),
    )
}

@SuppressLint("WrongConstant")
fun buildVirtualDisplayConfig(spec: VirtualDisplaySpec, reader: ImageReader): VirtualDisplayConfig =
    VirtualDisplayConfig.Builder(VIRTUAL_DISPLAY_NAME, spec.width, spec.height, spec.densityDpi)
        .setSurface(reader.surface)
        .setFlags(
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                VIRTUAL_DISPLAY_FLAG_TRUSTED or
                VIRTUAL_DISPLAY_FLAG_OWN_FOCUS or
                VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED,
        )
        .build()

@SuppressLint("PrivateApi")
suspend fun hideVirtualDisplayIme(displayId: Int): Result<Unit, DeviceError> = try {
    invokeHideVirtualDisplayIme(displayId)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    currentCoroutineContext().ensureActive()
    Result.Failure(displayImePolicyError(error))
} catch (error: LinkageError) {
    Result.Failure(displayImePolicyError(error))
}

@SuppressLint("PrivateApi")
private fun invokeHideVirtualDisplayIme(displayId: Int): Result<Unit, DeviceError> {
    val binder = resolveWindowManagerBinder()
        ?: return Result.Failure(DeviceError("hidden_launch_failed", "Window manager service is unavailable."))
    val serviceClass = Class.forName("android.view.IWindowManager")
    val service = Class.forName($$"android.view.IWindowManager$Stub")
        .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    serviceClass.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        .invoke(service, displayId, DISPLAY_IME_POLICY_HIDE)
    return Result.Success(Unit)
}

@SuppressLint("PrivateApi")
private fun resolveWindowManagerBinder(): IBinder? =
    Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
        .invoke(null, "window") as? IBinder

private fun displayImePolicyError(error: Throwable): DeviceError =
    DeviceError("hidden_launch_failed", unwrapInvocationTarget(error).message ?: "Hidden display creation failed.")

class ActiveVirtualDisplay(
    private val display: VirtualDisplay,
    private val reader: ImageReader,
    private val frameSignals: MutableSharedFlow<Unit>,
) {
    val displayId: Int = display.display.displayId
    private val frameLock = ReentrantLock()
    private val captureLock = ReentrantLock()
    private val renderLock = Mutex()
    private var frameThread: HandlerThread? = null
    private var released = false
    private var readerClosed = false
    private var hasFrame = false
    private var frameAt = 0L
    private var captureAfter = 0L
    private var frame: Image? = null
    private var capturing: Image? = null
    private var rendering: Image? = null

    fun startObserving() {
        val thread = HandlerThread("HiddenDisplayFrames-$displayId").apply { start() }
        frameThread = thread
        reader.setOnImageAvailableListener(
            { source -> if (acceptLatestFrame(source)) frameSignals.tryEmit(Unit) },
            Handler(thread.looper),
        )
    }

    fun discardFramesBeforeNow() = frameLock.withLock { captureAfter = System.nanoTime() }

    fun hasFreshFrame(): Boolean = frameLock.withLock { hasFrame && frameAt >= captureAfter }

    fun captureLatestFrame(context: Context, displayId: Int): Result<HiddenCaptureResult, DeviceError> = captureLock.withLock {
        val before = readHiddenDisplayGeometry(context, displayId).getOrElse { return@withLock Result.Failure(it) }
        val image = acquireFrameForCapture()
            ?: return@withLock Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
        try {
            encodeImageCapture(context, displayId, before, image)
        } finally {
            releaseCapturedFrame(image)
        }
    }

    suspend fun sendLatestFrameToProvider(provider: HiddenPreviewProviderGateway): Result<HiddenPreviewFrame?, DeviceError> =
        renderLock.withLock {
            val image = acquireFrameForRender() ?: return@withLock Result.Success(null)
            try { sendImageToProvider(image, provider) } finally { releaseRenderedFrame(image) }
        }

    private fun encodeImageCapture(context: Context, displayId: Int, before: HiddenDisplayGeometry, image: Image): Result<HiddenCaptureResult, DeviceError> {
        val hwResult = image.hardwareBuffer?.use { encodeHardwareBufferCapture(context, displayId, before, it) }
        if (hwResult != null) return hwResult
        val plane = image.planes[0]
        return encodeSoftwarePixelsCapture(context, displayId, before, image.width, image.height, plane.rowStride, plane.pixelStride, plane.buffer)
    }

    private suspend fun sendImageToProvider(image: Image, provider: HiddenPreviewProviderGateway): Result<HiddenPreviewFrame?, DeviceError> {
        val buffer = image.hardwareBuffer ?: return Result.Success(null)
        return buffer.use { hwBuffer ->
            when (val sent = provider.sendBuffer(hwBuffer)) {
                is Result.Success -> Result.Success(if (sent.value) HiddenPreviewFrame(image.width, image.height) else null)
                is Result.Failure -> sent
            }
        }
    }

    fun close() {
        val shouldStop = frameLock.withLock {
            if (released) false
            else {
                replaceFrameLocked(null)
                released = true
                hasFrame = false
                true
            }
        }
        if (!shouldStop) return
        runQuietly { reader.setOnImageAvailableListener(null, null) }
        runQuietly(display::release)
        frameThread?.let { thread -> runQuietly(thread::quitSafely) }
        frameThread = null
        frameLock.withLock { closeReaderIfIdleLocked() }
    }

    private fun acceptLatestFrame(source: ImageReader): Boolean = frameLock.withLock {
        if (released) return false
        val image = source.acquireLatestImage() ?: return false
        if (image.timestamp < captureAfter) { runQuietly(image::close); return false }
        replaceFrameLocked(image)
        hasFrame = true
        frameAt = image.timestamp
        true
    }

    private fun acquireFrameForCapture(): Image? = frameLock.withLock {
        if (released) null else frame?.also { capturing = it }
    }

    private fun releaseCapturedFrame(image: Image) = frameLock.withLock {
        capturing = null
        closeIfUnusedLocked(image)
        closeReaderIfIdleLocked()
    }

    private fun acquireFrameForRender(): Image? = frameLock.withLock {
        if (released) null else frame?.also { rendering = it }
    }

    private fun releaseRenderedFrame(image: Image) = frameLock.withLock {
        rendering = null
        closeIfUnusedLocked(image)
        closeReaderIfIdleLocked()
    }

    private fun closeReaderIfIdleLocked() {
        if (!canCloseReaderLocked()) return
        readerClosed = true
        runQuietly(reader::close)
    }

    private fun canCloseReaderLocked(): Boolean =
        released && !readerClosed && isReaderIdleLocked()

    private fun isReaderIdleLocked(): Boolean =
        capturing == null && rendering == null

    private fun closeIfUnusedLocked(image: Image) {
        if ((frame !== image) and (capturing !== image) and (rendering !== image)) runQuietly(image::close)
    }

    private fun replaceFrameLocked(image: Image?) {
        val old = frame
        frame = image
        if (old != null && old !== capturing && old !== rendering) runQuietly(old::close)
    }
}
