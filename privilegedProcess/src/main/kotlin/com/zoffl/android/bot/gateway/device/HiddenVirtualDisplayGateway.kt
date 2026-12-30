package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.companion.CompanionDeviceManager
import android.companion.virtual.VirtualDeviceManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.Image
import android.media.ImageReader
import android.net.MacAddress
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.DisplayMetrics
import android.view.Display
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.runQuietly
import java.util.concurrent.Executor
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class HiddenDisplayDescription(val geometry: HiddenDisplayGeometry, val taskId: Int?)
data class HiddenTakeoverEvent(val owner: String, val generation: Long)
data class HiddenOwnerDisplay(val displayId: Int, val isVirtual: Boolean, val geometry: HiddenDisplayGeometry)
data class HiddenPreviewFrame(val width: Int, val height: Int)

private const val DEFAULT_VIRTUAL_WIDTH = 720
private const val DEFAULT_VIRTUAL_HEIGHT = 1280
private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
private const val ASSOCIATION_PROFILE = "android.app.role.COMPANION_DEVICE_APP_STREAMING"
private const val ASSOCIATION_ADDRESS = "02:00:00:00:4d:42"
private const val VIRTUAL_DISPLAY_NAME = "com.zoffl.android.bot.HiddenDisplay"
private const val IME_CLASS_NAME = "com.zoffl.android.bot.AdbInputMethod"

class HiddenVirtualDisplayGateway(
    private val context: Context,
    private val shell: HiddenShell,
    private val previewProvider: HiddenPreviewProviderGateway,
    private val dispatchers: AppDispatchers,
) {
    private data class VirtualDisplaySpec(val width: Int, val height: Int, val densityDpi: Int)

    private val handleLock = Mutex()
    private val mutableFrameSignals = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val frameSignals: Flow<Unit> = mutableFrameSignals.asSharedFlow()

    private var virtualDevice: Any? = null
    private var activeDisplay: ActiveVirtualDisplay? = null
    private var closed: Boolean = false

    suspend fun ensureDisplay(): Result<Int, DeviceError> = withContext(dispatchers.io) {
        handleLock.withLock { ensureDisplayLocked() }
    }

    suspend fun discardFramesBeforeNow() = withContext(dispatchers.io) {
        handleLock.withLock { activeDisplay?.discardFramesBeforeNow() }
    }

    suspend fun hasFreshFrame(displayId: Int): Boolean = withContext(dispatchers.io) {
        handleLock.withLock {
            val current = activeDisplay
            current != null && (current.displayId == displayId) && current.hasFreshFrame()
        }
    }

    suspend fun readGeometry(displayId: Int): Result<HiddenDisplayGeometry, DeviceError> = withContext(dispatchers.io) {
        readHiddenDisplayGeometry(context, displayId)
    }

    suspend fun captureHiddenFrame(displayId: Int): Result<HiddenCaptureResult, DeviceError> = withContext(dispatchers.io) {
        val current = handleLock.withLock { activeDisplayForIdLocked(displayId) }
            ?: return@withContext Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        current.captureLatestFrame(context, displayId)
    }

    private fun activeDisplayForIdLocked(displayId: Int): ActiveVirtualDisplay? =
        if (closed) null else activeDisplayWithId(activeDisplay, displayId)

    private fun activeDisplayWithId(active: ActiveVirtualDisplay?, displayId: Int): ActiveVirtualDisplay? =
        active?.let { matchDisplayId(it, displayId) }

    private fun matchDisplayId(active: ActiveVirtualDisplay, displayId: Int): ActiveVirtualDisplay? =
        if (active.displayId == displayId) active else null

    suspend fun capturePhysicalDisplay(displayId: Int): Result<HiddenCaptureResult, DeviceError> = withContext(dispatchers.io) {
        capturePhysicalDisplayScreenshot(context, displayId)
    }

    suspend fun openPreview(appPackage: String): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        if (handleLock.withLock { closed }) return@withContext closedPreviewGatewayError()
        previewProvider.open(appPackage).handleFailure { return@withContext Result.Failure(it) }
        verifyPreviewOpenAfterAcquire()
    }

    suspend fun sendPreviewFrame(): Result<HiddenPreviewFrame?, DeviceError> =
        withContext(dispatchers.io) {
            val current = handleLock.withLock { if (closed) null else activeDisplay }
                ?: return@withContext Result.Success(null)
            current.sendLatestFrameToProvider(previewProvider)
        }

    suspend fun closePreview() {
        previewProvider.close()
    }

    suspend fun destroyDisplay() {
        withContext(NonCancellable + dispatchers.io) {
            handleLock.withLock { releaseActiveDisplayLocked() }
            mutableFrameSignals.tryEmit(Unit)
        }
    }

    suspend fun close() {
        withContext(NonCancellable + dispatchers.io) {
            handleLock.withLock {
                closed = true
                releaseActiveDisplayLocked()
                closeVirtualDeviceLocked()
            }
            previewProvider.close()
            mutableFrameSignals.tryEmit(Unit)
        }
    }

    private suspend fun ensureDisplayLocked(): Result<Int, DeviceError> {
        if (closed) return gatewayClosedError()
        currentCoroutineContext().ensureActive()
        activeDisplay?.let { return Result.Success(it.displayId) }
        return createAndStoreDisplayLocked()
    }

    private suspend fun createAndStoreDisplayLocked(): Result<Int, DeviceError> = try {
        val created = createDisplayForDefaultLocked().getOrElse { return Result.Failure(it) }
        storeOrDiscardDisplayLocked(created)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(hiddenCreationError(error))
    }

    private suspend fun storeOrDiscardDisplayLocked(created: ActiveVirtualDisplay): Result<Int, DeviceError> {
        if (shouldDiscardCreatedDisplay()) return discardCreatedDisplay(created)
        activeDisplay = created
        return Result.Success(created.displayId)
    }

    private suspend fun shouldDiscardCreatedDisplay(): Boolean = closed or !currentCoroutineContext().isActive

    private suspend fun discardCreatedDisplay(created: ActiveVirtualDisplay): Result<Int, DeviceError> {
        created.close()
        currentCoroutineContext().ensureActive()
        return gatewayClosedError()
    }

    private suspend fun createDisplayForDefaultLocked(): Result<ActiveVirtualDisplay, DeviceError> {
        val defaultDisplay = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        val devicePair = acquireVirtualDeviceLocked().getOrElse { return Result.Failure(it) }
        return createActiveDisplayForSpecLocked(devicePair.first, devicePair.second, virtualDisplaySpec(defaultDisplay))
    }

    private suspend fun acquireVirtualDeviceLocked(): Result<Pair<Any, Boolean>, DeviceError> {
        virtualDevice?.let { return Result.Success(it to true) }
        val fresh = createVirtualDeviceLocked().getOrElse { return Result.Failure(it) }
        if (closed || !currentCoroutineContext().isActive) {
            closeDeviceQuietly(fresh)
            currentCoroutineContext().ensureActive()
            return gatewayClosedError()
        }
        virtualDevice = fresh
        return Result.Success(fresh to false)
    }

    private suspend fun createVirtualDeviceLocked(): Result<Any, DeviceError> = try {
        val association = resolveAssociation().getOrElse { return Result.Failure(it) }
        buildVirtualDevice(association)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(hiddenCreationError(error))
    }

    @SuppressLint("PrivateApi")
    private fun buildVirtualDevice(association: Int): Result<Any, DeviceError> {
        val manager = createVirtualDeviceManager()
            ?: return Result.Failure(DeviceError("hidden_launch_failed", "Hidden apps require Android virtual device support."))
        val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
        val created = VirtualDeviceManager::class.java
            .getMethod("createVirtualDevice", Int::class.javaPrimitiveType, paramsClass)
            .invoke(manager, association, buildVirtualDeviceParams())
            ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not create the hidden virtual device."))
        return Result.Success(created)
    }

    @SuppressLint("PrivateApi")
    private fun createVirtualDeviceManager(): Any? {
        val serviceClass = Class.forName("android.companion.virtual.IVirtualDeviceManager")
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "virtualdevice") as? IBinder ?: return null
        val service = Class.forName($$"android.companion.virtual.IVirtualDeviceManager$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        return VirtualDeviceManager::class.java.getConstructor(serviceClass, Context::class.java).newInstance(service, context)
    }

    @SuppressLint("PrivateApi")
    private fun buildVirtualDeviceParams(): Any? {
        val builderClass = Class.forName($$"android.companion.virtual.VirtualDeviceParams$Builder")
        val builder = builderClass.getConstructor().newInstance()
        builderClass.getMethod("setLockState", Int::class.javaPrimitiveType).invoke(builder, 1)
        if (Build.VERSION.SDK_INT >= 35) {
            builderClass.getMethod("setInputMethodComponent", ComponentName::class.java)
                .invoke(builder, resolveInputMethodComponent())
        }
        return builderClass.getMethod("build").invoke(builder)
    }

    private fun resolveInputMethodComponent(): ComponentName {
        val matched = findAdbImeService(queryInputMethodServices())
        return if (matched != null) ComponentName(matched.serviceInfo.packageName, matched.serviceInfo.name)
        else ComponentName(context.packageName, IME_CLASS_NAME)
    }

    private fun queryInputMethodServices(): List<ResolveInfo> =
        captureResult({}) { context.packageManager.queryIntentServices(Intent("android.view.InputMethod"), 0) }
            .getOrElse { emptyList() }

    private fun findAdbImeService(services: List<ResolveInfo>): ResolveInfo? {
        val byName = HashMap<String, ResolveInfo>()
        for (service in services) byName.putIfAbsent(service.serviceInfo.name, service)
        return byName[IME_CLASS_NAME]
    }

    private fun hiddenCreationError(error: Exception): DeviceError =
        DeviceError("hidden_launch_failed", unwrapInvocationTarget(error).message ?: "Hidden display creation failed.")

    private fun virtualDisplaySpec(defaultDisplay: Display): VirtualDisplaySpec {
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
    private suspend fun createActiveDisplayForSpecLocked(device: Any, reused: Boolean, spec: VirtualDisplaySpec): Result<ActiveVirtualDisplay, DeviceError> {
        val reader = ImageReader.newInstance(
            spec.width, spec.height, PixelFormat.RGBA_8888, 4,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_READ_OFTEN,
        )
        var display: VirtualDisplay? = null
        var created: ActiveVirtualDisplay? = null
        return try {
            val config = buildDisplayConfig(spec, reader)
            display = openVirtualDisplayWithRetryLocked(device, reused, config).getOrElse { return Result.Failure(it) }
            created = ActiveVirtualDisplay(display, reader) { mutableFrameSignals.tryEmit(Unit) }
            created.startObserving(Handler(Looper.getMainLooper()))
            Result.Success(created)
        } finally {
            if (created == null) releaseDisplayResources(display, reader)
        }
    }

    @SuppressLint("WrongConstant")
    private fun buildDisplayConfig(spec: VirtualDisplaySpec, reader: ImageReader): VirtualDisplayConfig =
        VirtualDisplayConfig.Builder(VIRTUAL_DISPLAY_NAME, spec.width, spec.height, spec.densityDpi)
            .setSurface(reader.surface)
            .setFlags(DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or VIRTUAL_DISPLAY_FLAG_TRUSTED)
            .build()

    private suspend fun openVirtualDisplayWithRetryLocked(device: Any, reused: Boolean, config: VirtualDisplayConfig): Result<VirtualDisplay, DeviceError> =
        when (val attempt = createVirtualDisplayOnDevice(device, config)) {
            is Result.Success -> attempt
            is Result.Failure -> retryVirtualDisplayLocked(reused, attempt.error, config)
        }

    private suspend fun retryVirtualDisplayLocked(reused: Boolean, initialError: DeviceError, config: VirtualDisplayConfig): Result<VirtualDisplay, DeviceError> {
        closeVirtualDeviceLocked()
        if (!reused) return Result.Failure(initialError)
        val fresh = createVirtualDeviceLocked().getOrElse { return Result.Failure(it) }
        storeActiveVirtualDeviceLocked(fresh)
        return createVirtualDisplayOnDevice(fresh, config).also { if (it is Result.Failure) closeVirtualDeviceLocked() }
    }

    private suspend fun storeActiveVirtualDeviceLocked(device: Any) {
        if (!currentCoroutineContext().isActive) {
            closeDeviceQuietly(device)
            currentCoroutineContext().ensureActive()
        }
        virtualDevice = device
    }

    private fun createVirtualDisplayOnDevice(device: Any, config: VirtualDisplayConfig): Result<VirtualDisplay, DeviceError> = try {
        val raw = device.javaClass.getMethod(
            "createVirtualDisplay", VirtualDisplayConfig::class.java, Executor::class.java, VirtualDisplay.Callback::class.java,
        ).invoke(device, config, null, null)
        if (raw is VirtualDisplay) Result.Success(raw)
        else Result.Failure(DeviceError("hidden_launch_failed", "Android did not create the hidden display."))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(hiddenCreationError(error))
    }

    private suspend fun resolveAssociation(): Result<Int, DeviceError> {
        val user = Process.myUid() / 100000
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
        val existing = ownAssociation(manager)
        if (existing >= 0) return Result.Success(existing)
        shell.run(
            "cmd", "companiondevice", "associate", user.toString(), "com.android.shell", ASSOCIATION_ADDRESS, ASSOCIATION_PROFILE,
        ).handleFailure { return Result.Failure(it) }
        val created = ownAssociation(manager)
        return if (created < 0) Result.Failure(DeviceError("hidden_launch_failed", "Android could not authorize the hidden virtual device."))
        else Result.Success(created)
    }

    private fun ownAssociation(manager: CompanionDeviceManager): Int {
        val address = MacAddress.fromString(ASSOCIATION_ADDRESS)
        return manager.myAssociations.firstOrNull { address == it.deviceMacAddress && it.deviceProfile == ASSOCIATION_PROFILE }?.id ?: -1
    }

    private fun releaseActiveDisplayLocked() {
        val old = activeDisplay
        activeDisplay = null
        old?.close()
    }

    private fun closeVirtualDeviceLocked() {
        val device = virtualDevice ?: return
        virtualDevice = null
        closeDeviceQuietly(device)
    }

    private fun closeDeviceQuietly(device: Any) = runQuietly {
        device.javaClass.getMethod("close").invoke(device)
    }

    private fun releaseDisplayResources(display: VirtualDisplay?, reader: ImageReader) {
        display?.let { runQuietly(it::release) }
        runQuietly(reader::close)
    }

    private suspend fun verifyPreviewOpenAfterAcquire(): Result<Unit, DeviceError> {
        if (!handleLock.withLock { closed }) return Result.Success(Unit)
        previewProvider.close()
        return closedPreviewGatewayError()
    }

    private fun closedPreviewGatewayError(): Result<Unit, DeviceError> =
        Result.Failure(DeviceError("adb_failed", "Hidden display gateway is closed."))

    private fun <T> gatewayClosedError(): Result<T, DeviceError> =
        Result.Failure(DeviceError("hidden_launch_failed", "Hidden display gateway is closed."))

    private class ActiveVirtualDisplay(
        private val display: VirtualDisplay,
        private val reader: ImageReader,
        private val onFrameSignal: () -> Unit,
    ) {
        val displayId: Int = display.display.displayId
        private val frameLock = ReentrantLock()
        private val captureLock = ReentrantLock()
        private val renderLock = Mutex()
        private var released = false
        private var hasFrame = false
        private var frameAt = 0L
        private var captureAfter = 0L
        private var frame: Image? = null
        private var capturing: Image? = null
        private var rendering: Image? = null

        fun startObserving(handler: Handler) {
            reader.setOnImageAvailableListener({ source -> if (acceptLatestFrame(source)) onFrameSignal() }, handler)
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

        fun close() = captureLock.withLock {
            val alreadyReleased = frameLock.withLock {
                if (released) true
                else { replaceFrameLocked(null); released = true; hasFrame = false; false }
            }
            if (alreadyReleased) return@withLock
            runQuietly { reader.setOnImageAvailableListener(null, null) }
            runQuietly(display::release)
            runQuietly(reader::close)
        }

        private fun acceptLatestFrame(source: ImageReader): Boolean = frameLock.withLock {
            if (released) return false
            val image = source.acquireLatestImage() ?: return false
            if (image.timestamp < captureAfter) { image.close(); return false }
            replaceFrameLocked(image)
            hasFrame = true
            frameAt = image.timestamp
            true
        }

        private fun acquireFrameForCapture(): Image? = frameLock.withLock { frame?.also { capturing = it } }

        private fun releaseCapturedFrame(image: Image) = frameLock.withLock {
            capturing = null
            closeIfUnusedLocked(image)
        }

        private fun acquireFrameForRender(): Image? = frameLock.withLock { frame?.also { rendering = it } }

        private fun releaseRenderedFrame(image: Image) = frameLock.withLock {
            rendering = null
            closeIfUnusedLocked(image)
        }

        private fun closeIfUnusedLocked(image: Image) {
            if ((frame !== image) and (capturing !== image) and (rendering !== image)) image.close()
        }

        private fun replaceFrameLocked(image: Image?) {
            val old = frame
            frame = image
            if (old != null && old !== capturing && old !== rendering) old.close()
        }
    }
}
