package com.zoffl.mybot.gateway.device

import android.companion.CompanionDeviceManager
import android.companion.virtual.VirtualDeviceManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import androidx.core.graphics.scale
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class HiddenDisplayGeometry(val displayId: Int, val rotation: Int, val screenWidth: Int, val screenHeight: Int)
data class HiddenDisplayLaunch(val geometry: HiddenDisplayGeometry, val taskId: Int, val hidden: Boolean, val generation: Long)
data class HiddenDisplayDescription(val geometry: HiddenDisplayGeometry, val taskId: Int?)
data class HiddenCaptureResult(val geometry: HiddenDisplayGeometry, val width: Int, val height: Int, val pngBase64: String)
data class HiddenTakeoverEvent(val owner: String, val generation: Long)
data class HiddenOwnerDisplay(val displayId: Int, val isVirtual: Boolean, val geometry: HiddenDisplayGeometry)

const val VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION = 1.0 / 8.0
val VIRTUAL_SCREEN_PREVIEW_LINEAR_SCALE: Double = sqrt(VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION)

sealed interface HiddenPreviewEvent {
    data object Inactive : HiddenPreviewEvent
    data class Active(val width: Int, val height: Int) : HiddenPreviewEvent
}

// 720 pixels on the short side is optimal for AI image and text recognition.
private const val MAX_SCREENSHOT_SHORT_SIDE = 720
private const val DEFAULT_VIRTUAL_WIDTH = MAX_SCREENSHOT_SHORT_SIDE
private const val DEFAULT_VIRTUAL_HEIGHT = 1280
private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
private const val ASSOCIATION_PROFILE = "android.app.role.COMPANION_DEVICE_APP_STREAMING"
private const val VIRTUAL_DISPLAY_NAME = "MyBotHiddenDisplay"

private fun screenshotScale(width: Int, height: Int): Double =
    minOf(1.0, MAX_SCREENSHOT_SHORT_SIDE.toDouble() / minOf(width, height))

class HiddenDisplayController(
    private val context: Context,
    private val tasks: HiddenTasks,
    private val handler: Handler,
    private val inputMethod: String,
    private val shell: HiddenShell,
    private val ioDispatcher: CoroutineDispatcher,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val poolLock = Mutex()
    private val mutableTakeovers = MutableSharedFlow<HiddenTakeoverEvent>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val takeovers: Flow<HiddenTakeoverEvent> = mutableTakeovers.asSharedFlow()
    private val mutablePreviewEvents = MutableSharedFlow<HiddenPreviewEvent>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val previewEvents: Flow<HiddenPreviewEvent> = mutablePreviewEvents.asSharedFlow()
    private val previewSignals = Channel<Unit>(Channel.CONFLATED)
    private val previewSurfaceLock = Any()
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var previewSurface: Surface? = null
    @Volatile private var hasPreviewSurface = false
    @Volatile private var previewTarget: Target? = null
    private val previewEpoch = AtomicLong(0L)

    private var target: Target? = null
    private var owner: String? = null
    private var generation: Long = 0L
    private var idleJob: Job? = null
    private var virtualDevice: Any? = null
    private val associationAddress = "02:00:00:00:4d:42"

    init {
        scope.launch {
            var lastEpoch = -1L
            var lastEvent: HiddenPreviewEvent? = null
            for (signal in previewSignals) {
                if (!hasPreviewSurface) {
                    lastEvent = null
                    continue
                }
                val epoch = previewEpoch.get()
                if (epoch != lastEpoch) {
                    lastEpoch = epoch
                    lastEvent = null
                }
                val current = previewTarget
                if (current == null) {
                    if (lastEvent != HiddenPreviewEvent.Inactive) {
                        mutablePreviewEvents.tryEmit(HiddenPreviewEvent.Inactive)
                        lastEvent = HiddenPreviewEvent.Inactive
                    }
                    continue
                }
                val rendered = renderPreview(current)
                if (rendered != null) {
                    val next = HiddenPreviewEvent.Active(rendered.first, rendered.second)
                    if (hasPreviewSurface && lastEvent != next) {
                        mutablePreviewEvents.tryEmit(next)
                        lastEvent = next
                    }
                } else if (hasPreviewSurface && lastEvent != HiddenPreviewEvent.Inactive) {
                    mutablePreviewEvents.tryEmit(HiddenPreviewEvent.Inactive)
                    lastEvent = HiddenPreviewEvent.Inactive
                }
            }
        }
    }

    fun setPreviewSurface(surface: Surface?) {
        val valid = surface?.takeIf { it.isValid }
        val previous = synchronized(previewSurfaceLock) {
            val existing = previewSurface
            previewSurface = valid
            hasPreviewSurface = valid != null
            existing
        }
        if (previous != null && previous !== surface) {
            captureResult({}) { previous.release() }.handleFailure { }
        }
        if (surface != null && valid == null && surface !== previous) {
            captureResult({}) { surface.release() }.handleFailure { }
        }
        if (valid != null) {
            previewEpoch.incrementAndGet()
            previewSignals.trySend(Unit)
        }
    }

    suspend fun launchChecked(requestedOwner: String, spec: IntentLaunchSpec): Result<HiddenDisplayLaunch, DeviceError> = withContext(ioDispatcher) {
        poolLock.withLock {
            target?.let { active ->
                val current = tasks.tasks().getOrElse { return@withLock Result.Failure(it) }
                if (moved(active, current)) takeoverLocked(active)
            }
            launchLocked(requestedOwner, spec)
        }
    }

    suspend fun monitor() = withContext(ioDispatcher) {
        poolLock.withLock {
            val active = target ?: return@withLock
            val current = tasks.tasks().getOrElse { takeoverLocked(active); return@withLock }
            if (moved(active, current)) takeoverLocked(active)
            else current.filter { it.displayId == active.displayId }.forEach { active.recordTask(it.taskId) }
        }
    }

    suspend fun releaseOwner(requestedOwner: String) = withContext(ioDispatcher) {
        poolLock.withLock {
            if (owner != requestedOwner || target == null) return@withLock
            releaseToIdleLocked()
        }
    }

    suspend fun destroyPool() = withContext(ioDispatcher) {
        poolLock.withLock { destroyPoolLocked() }
    }

    suspend fun describeOwner(requestedOwner: String, expectedGeneration: Long?, strictVirtual: Boolean): Result<HiddenDisplayDescription, DeviceError> =
        withContext(ioDispatcher) {
            poolLock.withLock {
                val active = requireOwnedLocked(requestedOwner, expectedGeneration, strictVirtual).getOrElse { return@withLock Result.Failure(it) }
                val displayId = active?.displayId ?: 0
                val geom = geometry(displayId).getOrElse { return@withLock Result.Failure(it) }
                Result.Success(HiddenDisplayDescription(geom, active?.taskId()))
            }
        }

    suspend fun resolveDisplayForInput(
        requestedOwner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
        expectedGeometry: HiddenDisplayGeometry? = null,
        isTextInput: Boolean = false,
    ): Result<HiddenOwnerDisplay, DeviceError> = withContext(ioDispatcher) {
        poolLock.withLock {
            val active = requireOwnedLocked(requestedOwner, expectedGeneration, strictVirtual).getOrElse { return@withLock Result.Failure(it) }
            val displayId = active?.displayId ?: 0
            val geom = geometry(displayId).getOrElse { error ->
                if (error.code == "display_unavailable" && active != null && isTextInput) {
                    guardLocked(active).handleFailure { return@withLock Result.Failure(it) }
                }
                return@withLock Result.Failure(error)
            }
            if (expectedGeometry != null && (
                expectedGeometry.rotation != geom.rotation ||
                expectedGeometry.screenWidth != geom.screenWidth ||
                expectedGeometry.screenHeight != geom.screenHeight
            )) {
                return@withLock Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
            }
            Result.Success(HiddenOwnerDisplay(displayId, active != null, geom))
        }
    }

    suspend fun guardOwner(requestedOwner: String): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        poolLock.withLock {
            val active = if (owner == requestedOwner) target else null
            if (active != null) guardLocked(active) else Result.Success(Unit)
        }
    }

    suspend fun capture(requestedOwner: String, expectedGeneration: Long?, strictVirtual: Boolean): Result<HiddenCaptureResult, DeviceError> =
        withContext(ioDispatcher) {
            val active = poolLock.withLock {
                requireOwnedLocked(requestedOwner, expectedGeneration, strictVirtual).getOrElse { return@withContext Result.Failure(it) }
            }
            val displayId = active?.displayId ?: 0
            val geom = geometry(displayId).getOrElse { return@withContext Result.Failure(it) }
            val bitmap = if (active == null) capturePhysical().getOrElse { return@withContext Result.Failure(it) }
            else captureVirtual(active).getOrElse { return@withContext Result.Failure(it) }
            try {
                if (bitmap.width != geom.screenWidth || bitmap.height != geom.screenHeight) {
                    return@withContext Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
                }
                val scale = screenshotScale(bitmap.width, bitmap.height)
                val targetWidth = (bitmap.width * scale).roundToInt()
                val targetHeight = (bitmap.height * scale).roundToInt()
                val scaled = if (targetWidth == bitmap.width && targetHeight == bitmap.height) bitmap
                else bitmap.scale(targetWidth, targetHeight)
                val pngBase64: String
                val outW: Int
                val outH: Int
                try {
                    val png = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.PNG, 100, png)
                    outW = scaled.width; outH = scaled.height
                    pngBase64 = Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP)
                } finally {
                    if (scaled !== bitmap) scaled.recycle()
                }
                val after = geometry(displayId).getOrElse { return@withContext Result.Failure(it) }
                if (after != geom) return@withContext Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
                if (active != null) poolLock.withLock { guardLocked(active) }.handleFailure { return@withContext Result.Failure(it) }
                Result.Success(HiddenCaptureResult(geom, outW, outH, pngBase64))
            } finally {
                bitmap.recycle()
            }
        }

    override fun close() {
        val oldSurface = synchronized(previewSurfaceLock) {
            val existing = previewSurface
            previewSurface = null
            hasPreviewSurface = false
            existing
        }
        previewTarget = null
        previewSignals.close()
        idleJob?.cancel()
        idleJob = null
        scope.cancel()
        oldSurface?.let { captureResult({}) { it.release() }.handleFailure { } }
        val old = target
        target = null
        owner = null
        old?.let { captureResult({}) { it.close() }.handleFailure { } }
        closeVirtualDeviceLocked()
    }

    private suspend fun launchLocked(requestedOwner: String, spec: IntentLaunchSpec): Result<HiddenDisplayLaunch, DeviceError> {
        val intent = HiddenIntents.build(context, spec).getOrElse { return Result.Failure(it) }
        val resolved = intent.resolveActivity(context.packageManager)
            ?: return Result.Failure(DeviceError("hidden_launch_failed", "No app can open the hidden intent."))
        if (owner != null && owner != requestedOwner) return Result.Failure(DeviceError("busy", "busy"))
        val continuing = owner == requestedOwner && target != null
        val acquired = target ?: createDisplayLocked().getOrElse { return Result.Failure(it) }.also {
            target = it
            previewTarget = it
        }
        owner = requestedOwner
        generation += 1L
        idleJob?.cancel(); idleJob = null
        var launched = false
        try {
            val replacesTask = intent.flags and (Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0
            val sameActivity = continuing && !replacesTask && tasks.tasks().getOrElse { return Result.Failure(it) }.any { task ->
                task.taskId == acquired.taskId() && task.topPackageName == resolved.packageName &&
                    task.topClassName == resolved.className && task.displayId == acquired.displayId
            }
            if (!sameActivity) acquired.clearFrame()
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or if (continuing) 0 else Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            shell.command("am", "start", "-W", "--display", acquired.displayId.toString(), intent.toUri(Intent.URI_INTENT_SCHEME))
                .handleFailure { return Result.Failure(it.copy(code = "hidden_launch_failed")) }
            val deadline = SystemClock.uptimeMillis() + 5000
            while (SystemClock.uptimeMillis() < deadline) {
                currentCoroutineContext().ensureActive()
                for (task in tasks.tasks().getOrElse { return Result.Failure(it) }) {
                    if (task.displayId != acquired.displayId) continue
                    acquired.recordTask(task.taskId)
                    if (task.topPackageName == resolved.packageName) {
                        acquired.recordTask(task.taskId, selected = true)
                        val geom = geometry(acquired.displayId).getOrElse { return Result.Failure(it) }
                        launched = true
                        return Result.Success(HiddenDisplayLaunch(geom, acquired.taskId(), true, generation))
                    }
                }
                delay(50.milliseconds)
            }
            return Result.Failure(DeviceError("hidden_launch_failed", "Android did not start the app on the hidden display."))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden app launch failed."))
        } finally {
            if (!launched && !continuing) releaseToIdleLocked()
        }
    }

    private suspend fun requireOwnedLocked(requestedOwner: String, expectedGeneration: Long?, strictVirtual: Boolean): Result<Target?, DeviceError> {
        val active = if (owner == requestedOwner) target else null
        if (expectedGeneration != null && (active == null || generation != expectedGeneration)) {
            return Result.Failure(DeviceError("hidden_target_required", "The hidden target changed. Launch the app again."))
        }
        if (strictVirtual && (active == null || active.displayId <= 0)) {
            return Result.Failure(DeviceError("hidden_target_required", "Launch an app on a virtual display first."))
        }
        if (active != null) guardLocked(active).handleFailure { return Result.Failure(it) }
        return Result.Success(active)
    }

    private suspend fun guardLocked(active: Target): Result<Unit, DeviceError> {
        val current = tasks.tasks().getOrElse { return Result.Failure(it) }
        if (active.isTakenOver() || moved(active, current)) {
            takeoverLocked(active)
            return Result.Failure(DeviceError("user_takeover", "user_takeover"))
        }
        if (current.any { it.displayId == active.displayId }) return Result.Success(Unit)
        return Result.Failure(DeviceError("hidden_target_required", "hidden_target_required"))
    }

    private fun takeoverLocked(active: Target) {
        active.takeOver()
        owner?.let { mutableTakeovers.tryEmit(HiddenTakeoverEvent(it, generation)) }
        destroyPoolLocked()
    }

    private fun destroyPoolLocked() {
        idleJob?.cancel(); idleJob = null
        val old = target
        target = null; previewTarget = null; owner = null; generation += 1L
        old?.let { captureResult({}) { it.close() }.handleFailure { } }
        if (hasPreviewSurface) previewSignals.trySend(Unit)
    }

    private fun releaseToIdleLocked() {
        owner = null
        generation += 1L
        target?.clearFrame()
        if (hasPreviewSurface) previewSignals.trySend(Unit)
        val expectedGen = generation
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(60_000.milliseconds)
            poolLock.withLock {
                if (owner == null && generation == expectedGen) destroyPoolLocked()
            }
        }
    }

    private fun renderPreview(current: Target): Pair<Int, Int>? = synchronized(previewSurfaceLock) {
        val surface = previewSurface ?: return null
        if (!surface.isValid) {
            previewSurface = null
            hasPreviewSurface = false
            captureResult({}) { surface.release() }.handleFailure { }
            return null
        }
        val rendered = current.renderToSurface(surface, previewPaint)
        if (rendered == null && !surface.isValid) {
            previewSurface = null
            hasPreviewSurface = false
            captureResult({}) { surface.release() }.handleFailure { }
        }
        rendered
    }

    private suspend fun capturePhysical(): Result<Bitmap, DeviceError> {
        val process = try { ProcessBuilder("screencap", "-p").start() }
        catch (_: Exception) { return Result.Failure(DeviceError("screenshot_failed", "screenshot_failed")) }
        var decoded: Bitmap? = null
        var succeeded = false
        return try {
            currentCoroutineContext().ensureActive()
            decoded = BitmapFactory.decodeStream(process.inputStream)
            if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0 || decoded == null) {
                Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
            } else {
                succeeded = true
                Result.Success(decoded)
            }
        } finally {
            if (!succeeded) decoded?.recycle()
            if (process.isAlive) process.destroyForcibly()
            captureResult({}) { process.inputStream.close() }.handleFailure { }
            captureResult({}) { process.outputStream.close() }.handleFailure { }
            captureResult({}) { process.errorStream.close() }.handleFailure { }
        }
    }

    private suspend fun captureVirtual(active: Target): Result<Bitmap, DeviceError> {
        val deadline = SystemClock.uptimeMillis() + 3000
        while (!active.hasFreshFrame() && SystemClock.uptimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            poolLock.withLock { guardLocked(active) }.handleFailure { return Result.Failure(it) }
            delay(50.milliseconds)
        }
        return active.copyFrame()
    }

    private suspend fun createVirtualDeviceLocked(): Result<Any, DeviceError> {
        return try {
            val association = associationLocked().getOrElse { return Result.Failure(it) }
            val serviceClass = Class.forName("android.companion.virtual.IVirtualDeviceManager")
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "virtualdevice") as IBinder?
                ?: return Result.Failure(DeviceError("hidden_launch_failed", "Hidden apps require Android virtual device support."))
            val service = Class.forName($$"android.companion.virtual.IVirtualDeviceManager$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            val manager = VirtualDeviceManager::class.java.getConstructor(serviceClass, Context::class.java).newInstance(service, context)
            val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
            val builderClass = Class.forName($$"android.companion.virtual.VirtualDeviceParams$Builder")
            val builder = builderClass.getConstructor().newInstance()
            builderClass.getMethod("setLockState", Int::class.javaPrimitiveType).invoke(builder, 1)
            if (Build.VERSION.SDK_INT >= 35) {
                builderClass.getMethod("setInputMethodComponent", ComponentName::class.java)
                    .invoke(builder, ComponentName.unflattenFromString(inputMethod))
            }
            val params = builderClass.getMethod("build").invoke(builder)
            val created = VirtualDeviceManager::class.java.getMethod("createVirtualDevice", Int::class.javaPrimitiveType, paramsClass)
                .invoke(manager, association, params)
                ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not create the hidden virtual device."))
            Result.Success(created)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: InvocationTargetException) {
            val cause = error.targetException ?: error
            Result.Failure(DeviceError("hidden_launch_failed", cause.message ?: "Hidden display creation failed."))
        } catch (error: Exception) {
            Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden display creation failed."))
        }
    }

    private fun closeVirtualDeviceLocked() {
        val device = virtualDevice ?: return
        virtualDevice = null
        captureResult({}) { device.javaClass.getMethod("close").invoke(device) }.handleFailure { }
    }

    private fun createVirtualDisplayOnDevice(device: Any, config: VirtualDisplayConfig): Result<VirtualDisplay, DeviceError> {
        return try {
            val display = device.javaClass.getMethod(
                "createVirtualDisplay",
                VirtualDisplayConfig::class.java,
                Executor::class.java,
                VirtualDisplay.Callback::class.java,
            ).invoke(device, config, null, null) as? VirtualDisplay
            if (display == null) {
                Result.Failure(DeviceError("hidden_launch_failed", "Android did not create the hidden display."))
            } else {
                Result.Success(display)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: InvocationTargetException) {
            val cause = error.targetException ?: error
            Result.Failure(DeviceError("hidden_launch_failed", cause.message ?: "Hidden display creation failed."))
        } catch (error: Exception) {
            Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden display creation failed."))
        }
    }

    private suspend fun createDisplayLocked(): Result<Target, DeviceError> {
        return try {
            val defaultDisplay = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
            val reused = virtualDevice != null
            val device = virtualDevice ?: createVirtualDeviceLocked().getOrElse { return Result.Failure(it) }.also { virtualDevice = it }
            val metrics = DisplayMetrics().also(defaultDisplay::getRealMetrics)
            val sourceWidth = if (metrics.widthPixels > 0) metrics.widthPixels else DEFAULT_VIRTUAL_WIDTH
            val sourceHeight = if (metrics.heightPixels > 0) metrics.heightPixels else DEFAULT_VIRTUAL_HEIGHT
            val sourceDensity = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT
            val scale = screenshotScale(sourceWidth, sourceHeight)
            val width = (sourceWidth * scale).roundToInt()
            val height = (sourceHeight * scale).roundToInt()
            val densityDpi = (sourceDensity * scale).roundToInt().coerceAtLeast(1)
            val reader = ImageReader.newInstance(
                width,
                height,
                PixelFormat.RGBA_8888,
                4,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_READ_OFTEN,
            )
            var display: VirtualDisplay? = null
            var created: Target? = null
            try {
                val config = VirtualDisplayConfig.Builder(VIRTUAL_DISPLAY_NAME, width, height, densityDpi)
                    .setSurface(reader.surface)
                    .setFlags(
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                            VIRTUAL_DISPLAY_FLAG_TRUSTED,
                    )
                    .build()
                display = when (val attempt = createVirtualDisplayOnDevice(device, config)) {
                    is Result.Success -> attempt.value
                    is Result.Failure -> {
                        closeVirtualDeviceLocked()
                        if (!reused) return Result.Failure(attempt.error)
                        val fresh = createVirtualDeviceLocked().getOrElse { return Result.Failure(it) }.also { virtualDevice = it }
                        createVirtualDisplayOnDevice(fresh, config).getOrElse { retryError ->
                            closeVirtualDeviceLocked()
                            return Result.Failure(retryError)
                        }
                    }
                }
                created = Target(display, reader).also {
                    it.observeFrames(handler) {
                        if (hasPreviewSurface) previewSignals.trySend(Unit)
                    }
                }
                Result.Success(created)
            } finally {
                if (created == null) {
                    display?.let { captureResult({}) { it.release() }.handleFailure { } }
                    captureResult({}) { reader.close() }.handleFailure { }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden display creation failed."))
        }
    }

    private suspend fun associationLocked(): Result<Int, DeviceError> {
        val user = Process.myUid() / 100000
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
        val existing = ownAssociation(manager)
        if (existing >= 0) return Result.Success(existing)
        shell.command(
            "cmd",
            "companiondevice",
            "associate",
            user.toString(),
            "com.android.shell",
            associationAddress,
            ASSOCIATION_PROFILE,
        ).handleFailure { return Result.Failure(it) }
        val created = ownAssociation(manager)
        return if (created < 0) Result.Failure(DeviceError("hidden_launch_failed", "Android could not authorize the hidden virtual device."))
        else Result.Success(created)
    }

    private fun ownAssociation(manager: CompanionDeviceManager): Int {
        val address = MacAddress.fromString(associationAddress)
        return manager.myAssociations.firstOrNull { address == it.deviceMacAddress && it.deviceProfile == ASSOCIATION_PROFILE }?.id ?: -1
    }

    private fun moved(active: Target, currentTasks: List<RunningTaskSummary>): Boolean =
        currentTasks.any { it.taskId in active.taskIds() && it.displayId != active.displayId }

    private fun geometry(displayId: Int): Result<HiddenDisplayGeometry, DeviceError> {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        return Result.Success(HiddenDisplayGeometry(displayId, display.rotation, metrics.widthPixels, metrics.heightPixels))
    }

    private class Target(private val display: VirtualDisplay, private val reader: ImageReader) : Closeable {
        val displayId: Int = display.display.displayId
        private val frameLock = Any()
        private val captureLock = Any()
        private val renderLock = Any()
        private var selectedTaskId = -1
        private val trackedTaskIds = mutableSetOf<Int>()
        private var released = false
        private var takenOver = false
        private var hasFrame = false
        private var frameAt = 0L
        private var captureAfter = 0L
        private var frame: Image? = null
        private var capturing: Image? = null
        private var rendering: Image? = null

        fun taskId(): Int = synchronized(frameLock) { selectedTaskId }
        fun taskIds(): Set<Int> = synchronized(frameLock) { trackedTaskIds.toSet() }
        fun isTakenOver(): Boolean = synchronized(frameLock) { takenOver }
        fun hasFreshFrame(): Boolean = synchronized(frameLock) { hasFrame && frameAt >= captureAfter }
        fun takeOver() = synchronized(frameLock) { takenOver = true }
        fun recordTask(id: Int, selected: Boolean = false) = synchronized(frameLock) {
            if (selected) selectedTaskId = id
            trackedTaskIds.add(id)
            Unit
        }
        fun clearFrame() = synchronized(frameLock) {
            captureAfter = System.nanoTime()
            replaceFrame(null)
            hasFrame = false
        }

        fun copyFrame(): Result<Bitmap, DeviceError> = synchronized(captureLock) {
            val image = synchronized(frameLock) { frame?.also { capturing = it } }
                ?: return@synchronized Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
            try { Result.Success(toBitmap(image)) } finally {
                synchronized(frameLock) {
                    capturing = null
                    if (frame !== image && rendering !== image) image.close()
                }
            }
        }

        fun renderToSurface(surface: Surface, paint: Paint): Pair<Int, Int>? = synchronized(renderLock) {
            val image = synchronized(frameLock) { frame?.also { rendering = it } } ?: return@synchronized null
            try {
                val width = image.width
                val height = image.height
                val buffer = image.hardwareBuffer
                if (buffer != null) {
                    try {
                        val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, null)
                        if (hwBitmap != null) {
                            try {
                                val canvas = surface.lockHardwareCanvas()
                                try {
                                    canvas.drawBitmap(hwBitmap, null, Rect(0, 0, canvas.width, canvas.height), paint)
                                } finally {
                                    surface.unlockCanvasAndPost(canvas)
                                }
                            } finally {
                                hwBitmap.recycle()
                            }
                            width to height
                        } else {
                            renderSoftwareBitmap(image, surface, paint, width, height)
                        }
                    } finally {
                        buffer.close()
                    }
                } else {
                    renderSoftwareBitmap(image, surface, paint, width, height)
                }
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: IllegalStateException) {
                null
            } catch (_: Surface.OutOfResourcesException) {
                null
            } finally {
                synchronized(frameLock) {
                    rendering = null
                    if (frame !== image && capturing !== image) image.close()
                }
            }
        }

        fun observeFrames(handler: Handler, onFrame: () -> Unit) {
            reader.setOnImageAvailableListener({ source ->
                val accepted = synchronized(frameLock) {
                    if (released) return@setOnImageAvailableListener
                    val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                    if (image.timestamp < captureAfter) { image.close(); return@setOnImageAvailableListener }
                    replaceFrame(image); hasFrame = true; frameAt = image.timestamp
                    true
                }
                if (accepted) onFrame()
            }, handler)
        }

        private fun replaceFrame(image: Image?) {
            val old = frame
            frame = image
            if (old != null && old !== capturing && old !== rendering) old.close()
        }

        private fun renderSoftwareBitmap(
            image: Image,
            surface: Surface,
            paint: Paint,
            width: Int,
            height: Int,
        ): Pair<Int, Int> {
            val bitmap = copySoftwareBitmap(image)
            try {
                val canvas = surface.lockCanvas(null)
                try {
                    canvas.drawBitmap(bitmap, null, Rect(0, 0, canvas.width, canvas.height), paint)
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }
            } finally {
                bitmap.recycle()
            }
            return width to height
        }

        private fun toBitmap(image: Image): Bitmap {
            val buffer = image.hardwareBuffer
            if (buffer != null) {
                try {
                    val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, null)
                    if (hwBitmap != null) {
                        val copied = try {
                            hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            hwBitmap.recycle()
                        }
                        if (copied != null) return copied
                    }
                } finally {
                    buffer.close()
                }
            }
            return copySoftwareBitmap(image)
        }

        private fun copySoftwareBitmap(image: Image): Bitmap {
            val plane = image.planes[0]
            val buffer = plane.buffer.duplicate()
            buffer.rewind()
            val width = image.width
            val height = image.height
            val rowPixels = plane.rowStride / plane.pixelStride
            if (rowPixels > width && buffer.remaining() < rowPixels * height * 4) {
                val tight = ByteArray(width * height * 4)
                val rowBytes = width * 4
                for (y in 0 until height) {
                    buffer.position(y * plane.rowStride)
                    buffer.get(tight, y * rowBytes, rowBytes)
                }
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(tight))
                return bitmap
            }
            val padded = Bitmap.createBitmap(rowPixels, height, Bitmap.Config.ARGB_8888)
            var keepPadded = false
            return try {
                padded.copyPixelsFromBuffer(buffer)
                if (rowPixels == width) {
                    keepPadded = true
                    padded
                } else {
                    Bitmap.createBitmap(padded, 0, 0, width, height)
                }
            } finally {
                if (!keepPadded) padded.recycle()
            }
        }

        override fun close() = synchronized(captureLock) {
            synchronized(renderLock) {
                val alreadyReleased = synchronized(frameLock) {
                    if (released) true else { replaceFrame(null); released = true; hasFrame = false; false }
                }
                if (alreadyReleased) return@synchronized
                captureResult({}) { reader.setOnImageAvailableListener(null, null) }.handleFailure { }
                captureResult({}) { display.release() }.handleFailure { }
                captureResult({}) { reader.close() }.handleFailure { }
            }
        }
    }
}
