package com.zoffl.mybot.gateway.device

import android.annotation.SuppressLint
import android.companion.CompanionDeviceManager
import android.companion.virtual.VirtualDeviceManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import androidx.core.graphics.scale
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.lang.Process as SystemProcess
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

enum class PreviewRenderOutcome {
    Rendered,
    Skipped,
    Disconnected,
}

interface PreviewFrameSink : Closeable {
    fun sendFrame(buffer: HardwareBuffer): PreviewRenderOutcome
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
    private val previewSinkLock = Any()
    @Volatile private var previewSink: PreviewFrameSink? = null
    @Volatile private var previewTarget: Target? = null
    private val previewEpoch = AtomicLong(0L)

    private var target: Target? = null
    private var owner: String? = null
    private var generation: Long = 0L
    @Volatile private var alwaysOn = false
    private var idleJob: Job? = null
    private var virtualDevice: Any? = null
    private val associationAddress = "02:00:00:00:4d:42"

    private class PreviewLoopState {
        var lastEpoch: Long = -1L
        var lastEvent: HiddenPreviewEvent? = null
    }

    private data class VirtualDisplaySpec(val width: Int, val height: Int, val densityDpi: Int)

    init {
        scope.launch { runPreviewLoop() }
    }

    private suspend fun runPreviewLoop() {
        val state = PreviewLoopState()
        for (signal in previewSignals) {
            processPreviewSignal(state)
        }
    }

    private fun processPreviewSignal(state: PreviewLoopState) {
        if (previewSink == null) {
            state.lastEvent = null
            return
        }
        syncPreviewEpoch(state)
        val current = previewTarget
        if (current == null) {
            emitPreviewEvent(state, HiddenPreviewEvent.Inactive)
            return
        }
        val next = nextPreviewEvent(current)
        if (previewSink != null) emitPreviewEvent(state, next)
    }

    private fun syncPreviewEpoch(state: PreviewLoopState) {
        val epoch = previewEpoch.get()
        if (epoch != state.lastEpoch) {
            state.lastEpoch = epoch
            state.lastEvent = null
        }
    }

    private fun nextPreviewEvent(current: Target): HiddenPreviewEvent {
        val rendered = renderPreview(current)
        return if (rendered != null) HiddenPreviewEvent.Active(rendered.first, rendered.second)
        else HiddenPreviewEvent.Inactive
    }

    private fun emitPreviewEvent(state: PreviewLoopState, event: HiddenPreviewEvent) {
        if (state.lastEvent != event) {
            mutablePreviewEvents.tryEmit(event)
            state.lastEvent = event
        }
    }

    fun setPreviewSink(sink: PreviewFrameSink?) {
        val previous = synchronized(previewSinkLock) {
            val existing = previewSink
            previewSink = sink
            existing
        }
        if (previous != null && previous !== sink) {
            captureResult({}) { previous.close() }.handleFailure { }
        }
        if (sink != null) {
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

    fun isAlwaysOn(): Boolean = alwaysOn

    suspend fun setAlwaysOn(enabled: Boolean) = withContext(ioDispatcher) {
        poolLock.withLock { setAlwaysOnLocked(enabled) }
    }

    private fun setAlwaysOnLocked(enabled: Boolean) {
        alwaysOn = enabled
        if (enabled) {
            cancelIdleJobLocked()
        } else if (shouldScheduleIdleDestroyLocked()) {
            scheduleIdleDestroyLocked()
        }
    }

    private fun cancelIdleJobLocked() {
        idleJob?.cancel()
        idleJob = null
    }

    private fun shouldScheduleIdleDestroyLocked(): Boolean =
        target != null && owner == null && idleJob == null

    suspend fun releaseOwner(requestedOwner: String) = withContext(ioDispatcher) {
        poolLock.withLock {
            if (owner != requestedOwner || target == null) return@withLock
            releaseToIdleLocked()
        }
    }

    suspend fun releaseCurrentOwner() = withContext(ioDispatcher) {
        poolLock.withLock {
            if (owner != null) releaseToIdleLocked()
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
        resolveDisplayForInputWithLock(requestedOwner, expectedGeneration, strictVirtual, expectedGeometry, isTextInput)
    }

    private suspend fun resolveDisplayForInputWithLock(
        requestedOwner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        isTextInput: Boolean,
    ): Result<HiddenOwnerDisplay, DeviceError> = poolLock.withLock {
        resolveDisplayForInputLocked(requestedOwner, expectedGeneration, strictVirtual, expectedGeometry, isTextInput)
    }

    private suspend fun resolveDisplayForInputLocked(
        requestedOwner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        isTextInput: Boolean,
    ): Result<HiddenOwnerDisplay, DeviceError> {
        val active = requireOwnedLocked(requestedOwner, expectedGeneration, strictVirtual).getOrElse { return Result.Failure(it) }
        val displayId = displayIdOf(active)
        val geom = resolveGeometryForInputLocked(displayId, active, isTextInput).getOrElse { return Result.Failure(it) }
        return validateInputDisplay(displayId, active, geom, expectedGeometry)
    }

    private fun displayIdOf(active: Target?): Int = active?.displayId ?: 0

    private suspend fun resolveGeometryForInputLocked(
        displayId: Int,
        active: Target?,
        isTextInput: Boolean,
    ): Result<HiddenDisplayGeometry, DeviceError> = when (val geomResult = geometry(displayId)) {
        is Result.Success -> geomResult
        is Result.Failure -> guardUnavailableInputDisplay(geomResult.error, active, isTextInput)
    }

    private suspend fun guardUnavailableInputDisplay(
        error: DeviceError,
        active: Target?,
        isTextInput: Boolean,
    ): Result<HiddenDisplayGeometry, DeviceError> {
        if (active == null) return Result.Failure(error)
        return guardUnavailableTargetInput(error, active, isTextInput)
    }

    private suspend fun guardUnavailableTargetInput(
        error: DeviceError,
        active: Target,
        isTextInput: Boolean,
    ): Result<HiddenDisplayGeometry, DeviceError> {
        if (!isUnavailableTextInput(error, isTextInput)) return Result.Failure(error)
        return guardUnavailableFailure(error, active)
    }

    private suspend fun guardUnavailableFailure(
        error: DeviceError,
        active: Target,
    ): Result<HiddenDisplayGeometry, DeviceError> = when (val guarded = guardLocked(active)) {
        is Result.Success -> Result.Failure(error)
        is Result.Failure -> guarded
    }

    private fun isUnavailableTextInput(error: DeviceError, isTextInput: Boolean): Boolean {
        if (!isTextInput) return false
        return error.code == "display_unavailable"
    }

    private fun validateInputDisplay(
        displayId: Int,
        active: Target?,
        geom: HiddenDisplayGeometry,
        expectedGeometry: HiddenDisplayGeometry?,
    ): Result<HiddenOwnerDisplay, DeviceError> {
        if (expectedGeometry != null && !matchesGeometry(expectedGeometry, geom)) {
            return Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
        }
        return Result.Success(HiddenOwnerDisplay(displayId, active != null, geom))
    }

    private fun matchesGeometry(expected: HiddenDisplayGeometry, actual: HiddenDisplayGeometry): Boolean =
        expected.rotation == actual.rotation &&
            expected.screenWidth == actual.screenWidth &&
            expected.screenHeight == actual.screenHeight

    suspend fun guardOwner(requestedOwner: String): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        poolLock.withLock {
            val active = if (owner == requestedOwner) target else null
            if (active != null) guardLocked(active) else Result.Success(Unit)
        }
    }

    suspend fun capture(requestedOwner: String, expectedGeneration: Long?, strictVirtual: Boolean): Result<HiddenCaptureResult, DeviceError> =
        withContext(ioDispatcher) {
            captureOnIo(requestedOwner, expectedGeneration, strictVirtual)
        }

    private suspend fun captureOnIo(
        requestedOwner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
    ): Result<HiddenCaptureResult, DeviceError> {
        val active = acquireOwnedForCapture(requestedOwner, expectedGeneration, strictVirtual).getOrElse { return Result.Failure(it) }
        val displayId = displayIdOf(active)
        val geom = geometry(displayId).getOrElse { return Result.Failure(it) }
        val bitmap = captureRawBitmap(active).getOrElse { return Result.Failure(it) }
        return try {
            encodeAndVerifyCapture(active, displayId, geom, bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun acquireOwnedForCapture(
        requestedOwner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
    ): Result<Target?, DeviceError> = poolLock.withLock {
        requireOwnedLocked(requestedOwner, expectedGeneration, strictVirtual)
    }

    private suspend fun captureRawBitmap(active: Target?): Result<Bitmap, DeviceError> =
        if (active == null) capturePhysical() else captureVirtual(active)

    private suspend fun encodeAndVerifyCapture(
        active: Target?,
        displayId: Int,
        geom: HiddenDisplayGeometry,
        bitmap: Bitmap,
    ): Result<HiddenCaptureResult, DeviceError> {
        if (!matchesBitmapSize(bitmap, geom)) {
            return Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
        }
        val encoded = encodeCaptureBitmap(geom, bitmap)
        verifyCaptureGeometry(displayId, geom).handleFailure { return Result.Failure(it) }
        guardCapturedTarget(active).handleFailure { return Result.Failure(it) }
        return Result.Success(encoded)
    }

    private fun matchesBitmapSize(bitmap: Bitmap, geom: HiddenDisplayGeometry): Boolean =
        bitmap.width == geom.screenWidth && bitmap.height == geom.screenHeight

    private fun encodeCaptureBitmap(geom: HiddenDisplayGeometry, bitmap: Bitmap): HiddenCaptureResult {
        val scale = screenshotScale(bitmap.width, bitmap.height)
        val targetWidth = (bitmap.width * scale).roundToInt()
        val targetHeight = (bitmap.height * scale).roundToInt()
        val scaled = scaleBitmapIfNeeded(bitmap, targetWidth, targetHeight)
        return try {
            val png = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.PNG, 100, png)
            val pngBase64 = Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP)
            HiddenCaptureResult(geom, scaled.width, scaled.height, pngBase64)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    private fun scaleBitmapIfNeeded(bitmap: Bitmap, targetWidth: Int, targetHeight: Int): Bitmap =
        if (targetWidth == bitmap.width && targetHeight == bitmap.height) bitmap
        else bitmap.scale(targetWidth, targetHeight)

    private fun verifyCaptureGeometry(displayId: Int, before: HiddenDisplayGeometry): Result<Unit, DeviceError> {
        val after = geometry(displayId).getOrElse { return Result.Failure(it) }
        return if (after == before) Result.Success(Unit)
        else Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
    }

    private suspend fun guardCapturedTarget(active: Target?): Result<Unit, DeviceError> {
        if (active == null) return Result.Success(Unit)
        return poolLock.withLock { guardLocked(active) }
    }

    override fun close() {
        val oldSink = synchronized(previewSinkLock) {
            val existing = previewSink
            previewSink = null
            existing
        }
        previewTarget = null
        previewSignals.close()
        idleJob?.cancel()
        idleJob = null
        scope.cancel()
        oldSink?.let { captureResult({}) { it.close() }.handleFailure { } }
        val old = target
        target = null
        owner = null
        old?.let { captureResult({}) { it.close() }.handleFailure { } }
        closeVirtualDeviceLocked()
    }

    private suspend fun launchLocked(requestedOwner: String, spec: IntentLaunchSpec): Result<HiddenDisplayLaunch, DeviceError> {
        val prepared = prepareLaunchIntent(requestedOwner, spec).getOrElse { return Result.Failure(it) }
        val continuing = isContinuingOwnerLocked(requestedOwner)
        val acquired = acquireTargetLocked().getOrElse { return Result.Failure(it) }
        claimOwnerLocked(requestedOwner)
        return executeLaunchLocked(acquired, prepared.first, prepared.second, continuing)
    }

    private fun prepareLaunchIntent(requestedOwner: String, spec: IntentLaunchSpec): Result<Pair<Intent, ComponentName>, DeviceError> {
        val intent = HiddenIntents.build(context, spec).getOrElse { return Result.Failure(it) }
        val resolved = intent.resolveActivity(context.packageManager)
            ?: return Result.Failure(DeviceError("hidden_launch_failed", "No app can open the hidden intent."))
        if (owner != null && owner != requestedOwner) return Result.Failure(DeviceError("busy", "busy"))
        return Result.Success(intent to resolved)
    }

    private fun isContinuingOwnerLocked(requestedOwner: String): Boolean =
        owner == requestedOwner && target != null

    private suspend fun acquireTargetLocked(): Result<Target, DeviceError> {
        val existing = target
        if (existing != null) return Result.Success(existing)
        val created = createDisplayLocked().getOrElse { return Result.Failure(it) }
        target = created
        previewTarget = created
        return Result.Success(created)
    }

    private fun claimOwnerLocked(requestedOwner: String) {
        owner = requestedOwner
        generation += 1L
        cancelIdleJobLocked()
    }

    private suspend fun executeLaunchLocked(
        acquired: Target,
        intent: Intent,
        resolved: ComponentName,
        continuing: Boolean,
    ): Result<HiddenDisplayLaunch, DeviceError> {
        var launched = false
        return try {
            val result = startAndAwaitHiddenActivityLocked(acquired, intent, resolved, continuing)
            launched = result is Result.Success
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden app launch failed."))
        } finally {
            finalizeLaunchLocked(launched, continuing)
        }
    }

    private fun finalizeLaunchLocked(launched: Boolean, continuing: Boolean) {
        if (!launched && !continuing) releaseToIdleLocked()
    }

    private suspend fun startAndAwaitHiddenActivityLocked(
        acquired: Target,
        intent: Intent,
        resolved: ComponentName,
        continuing: Boolean,
    ): Result<HiddenDisplayLaunch, DeviceError> {
        prepareFreshFrameLocked(acquired, intent, resolved, continuing).handleFailure { return Result.Failure(it) }
        addLaunchFlags(intent, continuing)
        shell.command("am", "start", "-W", "--display", acquired.displayId.toString(), intent.toUri(Intent.URI_INTENT_SCHEME))
            .handleFailure { return Result.Failure(it.copy(code = "hidden_launch_failed")) }
        return awaitLaunchedTaskLocked(acquired, resolved.packageName)
    }

    private suspend fun prepareFreshFrameLocked(
        acquired: Target,
        intent: Intent,
        resolved: ComponentName,
        continuing: Boolean,
    ): Result<Unit, DeviceError> {
        val sameActivity = isSameActivityLocked(acquired, intent, resolved, continuing).getOrElse { return Result.Failure(it) }
        if (!sameActivity) acquired.expectFreshFrame()
        return Result.Success(Unit)
    }

    private suspend fun isSameActivityLocked(
        acquired: Target,
        intent: Intent,
        resolved: ComponentName,
        continuing: Boolean,
    ): Result<Boolean, DeviceError> {
        if (!continuing || intentReplacesTask(intent)) return Result.Success(false)
        val currentTasks = tasks.tasks().getOrElse { return Result.Failure(it) }
        return Result.Success(hasMatchingTask(currentTasks, acquired, resolved))
    }

    private fun hasMatchingTask(
        currentTasks: List<RunningTaskSummary>,
        acquired: Target,
        resolved: ComponentName,
    ): Boolean = currentTasks.any { matchesActiveTask(it, acquired, resolved) }

    private fun intentReplacesTask(intent: Intent): Boolean {
        val replaceMask = Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
            Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
            Intent.FLAG_ACTIVITY_CLEAR_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP
        return intent.flags and replaceMask != 0
    }

    private fun matchesActiveTask(task: RunningTaskSummary, acquired: Target, resolved: ComponentName): Boolean =
        task.taskId == acquired.taskId() &&
            task.displayId == acquired.displayId &&
            matchesComponent(task, resolved)

    private fun matchesComponent(task: RunningTaskSummary, resolved: ComponentName): Boolean =
        task.topPackageName == resolved.packageName && task.topClassName == resolved.className

    private fun addLaunchFlags(intent: Intent, continuing: Boolean) {
        val extra = if (continuing) 0 else Intent.FLAG_ACTIVITY_MULTIPLE_TASK
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or extra)
    }

    private suspend fun awaitLaunchedTaskLocked(acquired: Target, packageName: String): Result<HiddenDisplayLaunch, DeviceError> {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (SystemClock.uptimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val match = pollLaunchedTaskLocked(acquired, packageName).getOrElse { return Result.Failure(it) }
            if (match != null) return Result.Success(match)
            delay(50.milliseconds)
        }
        return Result.Failure(DeviceError("hidden_launch_failed", "Android did not start the app on the hidden display."))
    }

    private suspend fun pollLaunchedTaskLocked(acquired: Target, packageName: String): Result<HiddenDisplayLaunch?, DeviceError> {
        val currentTasks = tasks.tasks().getOrElse { return Result.Failure(it) }
        val matchedTask = findAndRecordLaunchedTask(acquired, packageName, currentTasks) ?: return Result.Success(null)
        acquired.recordTask(matchedTask.taskId, selected = true)
        val geom = geometry(acquired.displayId).getOrElse { return Result.Failure(it) }
        return Result.Success(HiddenDisplayLaunch(geom, acquired.taskId(), true, generation))
    }

    private fun findAndRecordLaunchedTask(
        acquired: Target,
        packageName: String,
        currentTasks: List<RunningTaskSummary>,
    ): RunningTaskSummary? {
        for (task in currentTasks) {
            if (task.displayId != acquired.displayId) continue
            acquired.recordTask(task.taskId)
            if (task.topPackageName == packageName) return task
        }
        return null
    }

    private suspend fun requireOwnedLocked(requestedOwner: String, expectedGeneration: Long?, strictVirtual: Boolean): Result<Target?, DeviceError> {
        val active = activeTargetForOwnerLocked(requestedOwner)
        validateTargetRequirementsLocked(active, expectedGeneration, strictVirtual).handleFailure { return Result.Failure(it) }
        if (active != null) guardLocked(active).handleFailure { return Result.Failure(it) }
        return Result.Success(active)
    }

    private fun activeTargetForOwnerLocked(requestedOwner: String): Target? =
        if (owner == requestedOwner) target else null

    private fun validateTargetRequirementsLocked(
        active: Target?,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
    ): Result<Unit, DeviceError> {
        if (isGenerationMismatchLocked(active, expectedGeneration)) {
            return Result.Failure(DeviceError("hidden_target_required", "The hidden target changed. Launch the app again."))
        }
        if (isMissingVirtualDisplay(active, strictVirtual)) {
            return Result.Failure(DeviceError("hidden_target_required", "Launch an app on a virtual display first."))
        }
        return Result.Success(Unit)
    }

    private fun isGenerationMismatchLocked(active: Target?, expectedGeneration: Long?): Boolean =
        expectedGeneration != null && (active == null || generation != expectedGeneration)

    private fun isMissingVirtualDisplay(active: Target?, strictVirtual: Boolean): Boolean =
        strictVirtual && (active == null || active.displayId <= 0)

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
        if (previewSink != null) previewSignals.trySend(Unit)
    }

    private fun releaseToIdleLocked() {
        owner = null
        generation += 1L
        idleJob?.cancel()
        idleJob = null
        if (!alwaysOn) scheduleIdleDestroyLocked()
    }

    private fun scheduleIdleDestroyLocked() {
        val expectedGen = generation
        idleJob?.cancel()
        idleJob = scope.launch { runIdleDestroy(expectedGen) }
    }

    private suspend fun runIdleDestroy(expectedGen: Long) {
        delay(60_000.milliseconds)
        poolLock.withLock { destroyIfStillIdleLocked(expectedGen) }
    }

    private fun destroyIfStillIdleLocked(expectedGen: Long) {
        if (owner == null && generation == expectedGen && !alwaysOn) destroyPoolLocked()
    }

    private fun renderPreview(current: Target): Pair<Int, Int>? = synchronized(previewSinkLock) {
        val sink = previewSink ?: return null
        val rendered = current.renderToSink(sink)
        if (rendered.second == PreviewRenderOutcome.Disconnected) {
            previewSink = null
            captureResult({}) { sink.close() }.handleFailure { }
            return null
        }
        if (rendered.second == PreviewRenderOutcome.Rendered) rendered.first else null
    }

    private suspend fun capturePhysical(): Result<Bitmap, DeviceError> {
        val process = startScreencapProcess()
            ?: return Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
        var decoded: Bitmap? = null
        var succeeded = false
        return try {
            currentCoroutineContext().ensureActive()
            decoded = BitmapFactory.decodeStream(process.inputStream)
            val result = finishScreencap(process, decoded)
            succeeded = result is Result.Success
            result
        } finally {
            cleanupScreencap(process, decoded, succeeded)
        }
    }

    private fun startScreencapProcess(): SystemProcess? = try {
        ProcessBuilder("screencap", "-p").start()
    } catch (_: Exception) {
        null
    }

    private fun finishScreencap(process: SystemProcess, decoded: Bitmap?): Result<Bitmap, DeviceError> {
        if (!process.waitFor(5, TimeUnit.SECONDS)) return screenshotFailed()
        return finishExitedScreencap(process, decoded)
    }

    private fun finishExitedScreencap(process: SystemProcess, decoded: Bitmap?): Result<Bitmap, DeviceError> {
        if (process.exitValue() != 0) return screenshotFailed()
        return finishDecodedScreencap(decoded)
    }

    private fun finishDecodedScreencap(decoded: Bitmap?): Result<Bitmap, DeviceError> =
        if (decoded != null) Result.Success(decoded) else screenshotFailed()

    private fun screenshotFailed(): Result<Bitmap, DeviceError> =
        Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))

    private fun cleanupScreencap(process: SystemProcess, decoded: Bitmap?, succeeded: Boolean) {
        recycleFailedBitmap(decoded, succeeded)
        destroyLiveProcess(process)
        closeQuietly(process.inputStream)
        closeQuietly(process.outputStream)
        closeQuietly(process.errorStream)
    }

    private fun recycleFailedBitmap(decoded: Bitmap?, succeeded: Boolean) {
        if (!succeeded) recycleIfPresent(decoded)
    }

    private fun recycleIfPresent(decoded: Bitmap?) {
        decoded?.recycle()
    }

    private fun destroyLiveProcess(process: SystemProcess) {
        if (process.isAlive) process.destroyForcibly()
    }

    private fun closeQuietly(closeable: Closeable) {
        captureResult({}) { closeable.close() }.handleFailure { }
    }

    private suspend fun captureVirtual(active: Target): Result<Bitmap, DeviceError> =
        when (val awaited = awaitFreshFrame(active, SystemClock.uptimeMillis() + 3000)) {
            is Result.Success -> active.copyFrame()
            is Result.Failure -> awaited
        }

    private suspend fun awaitFreshFrame(active: Target, deadline: Long): Result<Unit, DeviceError> {
        var guardResult: Result<Unit, DeviceError> = Result.Success(Unit)
        while (shouldContinueFreshFrameWait(active, deadline, guardResult)) {
            guardResult = waitForFreshFrameStep(active)
        }
        return guardResult
    }

    private fun shouldContinueFreshFrameWait(
        active: Target,
        deadline: Long,
        lastResult: Result<Unit, DeviceError>,
    ): Boolean {
        if (lastResult is Result.Failure) return false
        return needsFreshFrameWait(active, deadline)
    }

    private fun needsFreshFrameWait(active: Target, deadline: Long): Boolean {
        if (active.hasFreshFrame()) return false
        return isBeforeDeadline(deadline)
    }

    private fun isBeforeDeadline(deadline: Long): Boolean =
        SystemClock.uptimeMillis() < deadline

    private suspend fun waitForFreshFrameStep(active: Target): Result<Unit, DeviceError> {
        currentCoroutineContext().ensureActive()
        val guarded = poolLock.withLock { guardLocked(active) }
        if (guarded is Result.Failure) return guarded
        delay(50.milliseconds)
        return Result.Success(Unit)
    }

    private suspend fun createVirtualDeviceLocked(): Result<Any, DeviceError> {
        return try {
            val association = associationLocked().getOrElse { return Result.Failure(it) }
            buildVirtualDevice(association)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(hiddenCreationError(error))
        }
    }

    private fun buildVirtualDevice(association: Int): Result<Any, DeviceError> {
        val manager = createVirtualDeviceManager()
            ?: return Result.Failure(DeviceError("hidden_launch_failed", "Hidden apps require Android virtual device support."))
        val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
        val params = buildVirtualDeviceParams()
        val created = VirtualDeviceManager::class.java.getMethod("createVirtualDevice", Int::class.javaPrimitiveType, paramsClass)
            .invoke(manager, association, params)
            ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not create the hidden virtual device."))
        return Result.Success(created)
    }

    private fun createVirtualDeviceManager(): Any? {
        val serviceClass = Class.forName("android.companion.virtual.IVirtualDeviceManager")
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "virtualdevice") as IBinder? ?: return null
        val service = Class.forName($$"android.companion.virtual.IVirtualDeviceManager$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        return VirtualDeviceManager::class.java.getConstructor(serviceClass, Context::class.java).newInstance(service, context)
    }

    private fun buildVirtualDeviceParams(): Any? {
        val builderClass = Class.forName($$"android.companion.virtual.VirtualDeviceParams$Builder")
        val builder = builderClass.getConstructor().newInstance()
        builderClass.getMethod("setLockState", Int::class.javaPrimitiveType).invoke(builder, 1)
        if (Build.VERSION.SDK_INT >= 35) {
            builderClass.getMethod("setInputMethodComponent", ComponentName::class.java)
                .invoke(builder, ComponentName.unflattenFromString(inputMethod))
        }
        return builderClass.getMethod("build").invoke(builder)
    }

    private fun hiddenCreationError(error: Exception): DeviceError {
        val cause = if (error is InvocationTargetException) error.targetException ?: error else error
        return DeviceError("hidden_launch_failed", cause.message ?: "Hidden display creation failed.")
    }

    private fun closeVirtualDeviceLocked() {
        val device = virtualDevice ?: return
        virtualDevice = null
        captureResult({}) { device.javaClass.getMethod("close").invoke(device) }.handleFailure { }
    }

    private fun createVirtualDisplayOnDevice(device: Any, config: VirtualDisplayConfig): Result<VirtualDisplay, DeviceError> =
        try {
            invokeCreateVirtualDisplay(device, config)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(hiddenCreationError(error))
        }

    private fun invokeCreateVirtualDisplay(device: Any, config: VirtualDisplayConfig): Result<VirtualDisplay, DeviceError> {
        val raw = device.javaClass.getMethod(
            "createVirtualDisplay",
            VirtualDisplayConfig::class.java,
            Executor::class.java,
            VirtualDisplay.Callback::class.java,
        ).invoke(device, config, null, null)
        return if (raw is VirtualDisplay) {
            Result.Success(raw)
        } else {
            Result.Failure(DeviceError("hidden_launch_failed", "Android did not create the hidden display."))
        }
    }

    @SuppressLint("WrongConstant")
    private suspend fun createDisplayLocked(): Result<Target, DeviceError> = try {
        createDisplayForDefaultLocked()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(hiddenDisplayCreationError(error))
    }

    private fun hiddenDisplayCreationError(error: Exception): DeviceError =
        DeviceError("hidden_launch_failed", error.message ?: "Hidden display creation failed.")

    private suspend fun createDisplayForDefaultLocked(): Result<Target, DeviceError> {
        val defaultDisplay = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        return createDisplayWithDeviceLocked(defaultDisplay)
    }

    private suspend fun createDisplayWithDeviceLocked(defaultDisplay: Display): Result<Target, DeviceError> =
        when (val devicePair = acquireVirtualDeviceLocked()) {
            is Result.Success -> createTargetForSpecLocked(
                devicePair.value.first,
                devicePair.value.second,
                virtualDisplaySpec(defaultDisplay),
            )
            is Result.Failure -> devicePair
        }

    private suspend fun acquireVirtualDeviceLocked(): Result<Pair<Any, Boolean>, DeviceError> {
        val existing = virtualDevice
        if (existing != null) return Result.Success(existing to true)
        val fresh = createVirtualDeviceLocked().getOrElse { return Result.Failure(it) }
        virtualDevice = fresh
        return Result.Success(fresh to false)
    }

    private fun virtualDisplaySpec(defaultDisplay: Display): VirtualDisplaySpec {
        val metrics = DisplayMetrics().also(defaultDisplay::getRealMetrics)
        val sourceWidth = positiveOrDefault(metrics.widthPixels, DEFAULT_VIRTUAL_WIDTH)
        val sourceHeight = positiveOrDefault(metrics.heightPixels, DEFAULT_VIRTUAL_HEIGHT)
        val sourceDensity = positiveOrDefault(metrics.densityDpi, DisplayMetrics.DENSITY_DEFAULT)
        val scale = screenshotScale(sourceWidth, sourceHeight)
        val width = (sourceWidth * scale).roundToInt()
        val height = (sourceHeight * scale).roundToInt()
        val densityDpi = (sourceDensity * scale).roundToInt().coerceAtLeast(1)
        return VirtualDisplaySpec(width, height, densityDpi)
    }

    private fun positiveOrDefault(value: Int, fallback: Int): Int = if (value > 0) value else fallback

    @SuppressLint("WrongConstant")
    private suspend fun createTargetForSpecLocked(device: Any, reused: Boolean, spec: VirtualDisplaySpec): Result<Target, DeviceError> {
        val reader = newDisplayImageReader(spec)
        var display: VirtualDisplay? = null
        var created: Target? = null
        return try {
            val config = buildDisplayConfig(spec, reader)
            display = openVirtualDisplayWithRetryLocked(device, reused, config).getOrElse { return Result.Failure(it) }
            created = newObservedTarget(display, reader)
            Result.Success(created)
        } finally {
            if (created == null) releaseDisplayResources(display, reader)
        }
    }

    @SuppressLint("WrongConstant")
    private fun newDisplayImageReader(spec: VirtualDisplaySpec): ImageReader = ImageReader.newInstance(
        spec.width,
        spec.height,
        PixelFormat.RGBA_8888,
        4,
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_READ_OFTEN,
    )

    @SuppressLint("WrongConstant")
    private fun buildDisplayConfig(spec: VirtualDisplaySpec, reader: ImageReader): VirtualDisplayConfig =
        VirtualDisplayConfig.Builder(VIRTUAL_DISPLAY_NAME, spec.width, spec.height, spec.densityDpi)
            .setSurface(reader.surface)
            .setFlags(
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    VIRTUAL_DISPLAY_FLAG_TRUSTED,
            )
            .build()

    private suspend fun openVirtualDisplayWithRetryLocked(
        device: Any,
        reused: Boolean,
        config: VirtualDisplayConfig,
    ): Result<VirtualDisplay, DeviceError> = when (val attempt = createVirtualDisplayOnDevice(device, config)) {
        is Result.Success -> attempt
        is Result.Failure -> retryVirtualDisplayLocked(reused, attempt.error, config)
    }

    private suspend fun retryVirtualDisplayLocked(
        reused: Boolean,
        initialError: DeviceError,
        config: VirtualDisplayConfig,
    ): Result<VirtualDisplay, DeviceError> {
        closeVirtualDeviceLocked()
        if (!reused) return Result.Failure(initialError)
        val fresh = createVirtualDeviceLocked().getOrElse { return Result.Failure(it) }
        virtualDevice = fresh
        return createVirtualDisplayOnDevice(fresh, config).also {
            if (it is Result.Failure) closeVirtualDeviceLocked()
        }
    }

    private fun newObservedTarget(display: VirtualDisplay, reader: ImageReader): Target =
        Target(display, reader).also {
            it.observeFrames(handler) {
                if (previewSink != null) previewSignals.trySend(Unit)
            }
        }

    private fun releaseDisplayResources(display: VirtualDisplay?, reader: ImageReader) {
        display?.let { captureResult({}) { it.release() }.handleFailure { } }
        captureResult({}) { reader.close() }.handleFailure { }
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
        fun expectFreshFrame() = synchronized(frameLock) {
            captureAfter = System.nanoTime()
        }

        fun copyFrame(): Result<Bitmap, DeviceError> = synchronized(captureLock) {
            val image = acquireFrameForCapture()
                ?: return@synchronized Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
            try {
                Result.Success(toBitmap(image))
            } finally {
                releaseCapturedFrame(image)
            }
        }

        private fun acquireFrameForCapture(): Image? = synchronized(frameLock) {
            val current = frame
            if (current != null) capturing = current
            current
        }

        private fun releaseCapturedFrame(image: Image) = synchronized(frameLock) {
            capturing = null
            closeIfUnusedLocked(image, rendering)
        }

        fun renderToSink(sink: PreviewFrameSink): Pair<Pair<Int, Int>?, PreviewRenderOutcome> = synchronized(renderLock) {
            val image = acquireFrameForRender() ?: return@synchronized null to PreviewRenderOutcome.Skipped
            try {
                sendImageToSink(image, sink)
            } finally {
                releaseRenderedFrame(image)
            }
        }

        private fun acquireFrameForRender(): Image? = synchronized(frameLock) {
            val current = frame
            if (current != null) rendering = current
            current
        }

        private fun sendImageToSink(image: Image, sink: PreviewFrameSink): Pair<Pair<Int, Int>?, PreviewRenderOutcome> {
            val buffer = image.hardwareBuffer ?: return null to PreviewRenderOutcome.Skipped
            val outcome = try {
                sink.sendFrame(buffer)
            } finally {
                buffer.close()
            }
            return if (outcome == PreviewRenderOutcome.Rendered) (image.width to image.height) to outcome else null to outcome
        }

        private fun releaseRenderedFrame(image: Image) = synchronized(frameLock) {
            rendering = null
            closeIfUnusedLocked(image, capturing)
        }

        private fun closeIfUnusedLocked(image: Image, other: Image?) {
            if (frame !== image) closeIfDifferent(image, other)
        }

        private fun closeIfDifferent(image: Image, other: Image?) {
            if (other !== image) image.close()
        }

        fun observeFrames(handler: Handler, onFrame: () -> Unit) {
            reader.setOnImageAvailableListener({ source ->
                if (acceptLatestFrame(source)) onFrame()
            }, handler)
        }

        private fun acceptLatestFrame(source: ImageReader): Boolean = synchronized(frameLock) {
            if (released) return false
            acquireAndStoreFrameLocked(source)
        }

        private fun acquireAndStoreFrameLocked(source: ImageReader): Boolean {
            val image = source.acquireLatestImage() ?: return false
            return storeFrameIfFreshLocked(image)
        }

        private fun storeFrameIfFreshLocked(image: Image): Boolean {
            if (image.timestamp < captureAfter) {
                image.close()
                return false
            }
            replaceFrame(image)
            hasFrame = true
            frameAt = image.timestamp
            return true
        }

        private fun replaceFrame(image: Image?) {
            val old = frame
            frame = image
            if (old != null && old !== capturing && old !== rendering) old.close()
        }

        private fun toBitmap(image: Image): Bitmap =
            copyHardwareBitmap(image.hardwareBuffer) ?: copySoftwareBitmap(image)

        private fun copyHardwareBitmap(buffer: HardwareBuffer?): Bitmap? {
            if (buffer == null) return null
            return try {
                copyWrappedHardwareBitmap(Bitmap.wrapHardwareBuffer(buffer, null))
            } finally {
                buffer.close()
            }
        }

        private fun copyWrappedHardwareBitmap(hwBitmap: Bitmap?): Bitmap? {
            if (hwBitmap == null) return null
            return try {
                hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
            } finally {
                hwBitmap.recycle()
            }
        }

        private fun copySoftwareBitmap(image: Image): Bitmap {
            val plane = image.planes[0]
            val buffer = plane.buffer.duplicate()
            buffer.rewind()
            val width = image.width
            val height = image.height
            val rowPixels = plane.rowStride / plane.pixelStride
            if (needsTightCopy(rowPixels, width, height, buffer)) {
                return copyTightBitmap(buffer, plane.rowStride, width, height)
            }
            return copyPaddedBitmap(buffer, rowPixels, width, height)
        }

        private fun needsTightCopy(rowPixels: Int, width: Int, height: Int, buffer: ByteBuffer): Boolean {
            if (rowPixels <= width) return false
            return isBufferShort(buffer, rowPixels * height * 4)
        }

        private fun isBufferShort(buffer: ByteBuffer, requiredBytes: Int): Boolean =
            buffer.remaining() < requiredBytes

        private fun copyTightBitmap(buffer: ByteBuffer, rowStride: Int, width: Int, height: Int): Bitmap {
            val tight = ByteArray(width * height * 4)
            val rowBytes = width * 4
            for (y in 0 until height) {
                buffer.position(y * rowStride)
                buffer.get(tight, y * rowBytes, rowBytes)
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(tight))
            return bitmap
        }

        private fun copyPaddedBitmap(buffer: ByteBuffer, rowPixels: Int, width: Int, height: Int): Bitmap {
            val padded = createPaddedBitmap(buffer, rowPixels, height)
            if (rowPixels == width) return padded
            return cropAndRecyclePadded(padded, width, height)
        }

        private fun createPaddedBitmap(buffer: ByteBuffer, rowPixels: Int, height: Int): Bitmap {
            val padded = Bitmap.createBitmap(rowPixels, height, Bitmap.Config.ARGB_8888)
            var copied = false
            return try {
                padded.copyPixelsFromBuffer(buffer)
                copied = true
                padded
            } finally {
                if (!copied) padded.recycle()
            }
        }

        private fun cropAndRecyclePadded(padded: Bitmap, width: Int, height: Int): Bitmap = try {
            Bitmap.createBitmap(padded, 0, 0, width, height)
        } finally {
            padded.recycle()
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
