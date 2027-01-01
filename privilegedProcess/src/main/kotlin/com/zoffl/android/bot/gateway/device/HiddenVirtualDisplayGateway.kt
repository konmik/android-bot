package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.companion.CompanionDeviceManager
import android.companion.virtual.VirtualDeviceManager
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.ImageReader
import android.net.MacAddress
import android.os.IBinder
import android.os.Process
import android.view.Display
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.runQuietly
import java.io.Closeable
import java.util.concurrent.Executor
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

private const val ASSOCIATION_PROFILE = "android.app.role.COMPANION_DEVICE_APP_STREAMING"
private const val ASSOCIATION_ADDRESS = "02:00:00:00:4d:42"

class HiddenVirtualDisplayGateway(
    private val context: Context,
    private val shell: HiddenShell,
    private val previewProvider: HiddenPreviewProviderGateway,
    private val dispatchers: AppDispatchers,
) {
    private val handleLock = Mutex()
    private val previewLock = Mutex()
    private val mutableFrameSignals = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val frameSignals: Flow<Unit> = mutableFrameSignals.asSharedFlow()

    private var virtualDevice: Any? = null
    private var activeDisplay: ActiveVirtualDisplay? = null
    private var virtualKeyboard: Closeable? = null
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
        runDisplayOperation("display_unavailable", "display_unavailable") {
            readHiddenDisplayGeometry(context, displayId)
        }
    }

    suspend fun captureHiddenFrame(displayId: Int): Result<HiddenCaptureResult, DeviceError> = withContext(dispatchers.io) {
        val current = handleLock.withLock { activeDisplayForIdLocked(displayId) }
            ?: return@withContext Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        val captured = runDisplayOperation("screenshot_failed", "screenshot_failed") {
            current.captureLatestFrame(context, displayId)
        }.getOrElse { return@withContext Result.Failure(it) }
        verifyDisplayStillCurrent(current, captured)
    }

    private suspend fun verifyDisplayStillCurrent(
        current: ActiveVirtualDisplay,
        captured: HiddenCaptureResult,
    ): Result<HiddenCaptureResult, DeviceError> {
        val valid = handleLock.withLock { !closed && activeDisplay === current }
        return if (valid) Result.Success(captured)
        else Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
    }

    private fun activeDisplayForIdLocked(displayId: Int): ActiveVirtualDisplay? =
        activeDisplay?.takeIf { !closed && it.displayId == displayId }

    suspend fun capturePhysicalDisplay(displayId: Int): Result<HiddenCaptureResult, DeviceError> = withContext(dispatchers.io) {
        runDisplayOperation("screenshot_failed", "screenshot_failed") {
            capturePhysicalDisplayScreenshot(context, displayId)
        }
    }

    suspend fun openPreview(appPackage: String): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        previewLock.withLock { openPreviewLocked(appPackage) }
    }

    private suspend fun openPreviewLocked(appPackage: String): Result<Unit, DeviceError> =
        if (isGatewayClosed()) closedPreviewGatewayError() else openAndVerifyPreview(appPackage)

    private suspend fun openAndVerifyPreview(appPackage: String): Result<Unit, DeviceError> {
        var opened = false
        return try {
            val result = previewProvider.open(appPackage)
            opened = result is Result.Success
            finishPreviewOpen(result)
        } finally {
            releasePreviewIfInvalid(opened)
        }
    }

    private suspend fun finishPreviewOpen(result: Result<Unit, DeviceError>): Result<Unit, DeviceError> =
        result.flatMap { verifyPreviewStillOpen() }

    private suspend fun verifyPreviewStillOpen(): Result<Unit, DeviceError> =
        if (!isGatewayClosed()) Result.Success(Unit) else closedPreviewGatewayError()

    private suspend fun releasePreviewIfInvalid(opened: Boolean) {
        if (!opened) return
        if (!shouldReleasePreviewOnExit()) return
        withContext(NonCancellable) { previewProvider.close() }
    }

    private suspend fun shouldReleasePreviewOnExit(): Boolean =
        (!currentCoroutineContext().isActive) or isGatewayClosed()

    suspend fun sendPreviewFrame(): Result<HiddenPreviewFrame?, DeviceError> = withContext(dispatchers.io) {
        val current = handleLock.withLock { if (closed) null else activeDisplay }
            ?: return@withContext Result.Success(null)
        renderPreviewForCurrentDisplay(current)
    }

    private suspend fun renderPreviewForCurrentDisplay(current: ActiveVirtualDisplay): Result<HiddenPreviewFrame?, DeviceError> {
        val rendered = runDisplayOperation("adb_failed", "Failed to send preview frame.") {
            current.sendLatestFrameToProvider(previewProvider)
        }.getOrElse { return Result.Failure(it) }
        return verifyPreviewDisplayCurrent(current, rendered)
    }

    private suspend fun verifyPreviewDisplayCurrent(
        current: ActiveVirtualDisplay,
        rendered: HiddenPreviewFrame?,
    ): Result<HiddenPreviewFrame?, DeviceError> {
        val valid = handleLock.withLock { (!closed) and (activeDisplay === current) }
        return Result.Success(if (valid) rendered else null)
    }

    suspend fun closePreview() = withContext(NonCancellable + dispatchers.io) {
        previewLock.withLock { previewProvider.close() }
    }

    suspend fun sendVirtualKeyEvents(displayId: Int, events: List<VirtualKeyStep>): Result<Unit, DeviceError> =
        withContext(dispatchers.io) {
            handleLock.withLock { sendVirtualKeyEventsLocked(displayId, events) }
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
            previewLock.withLock { previewProvider.close() }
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
    } catch (error: LinkageError) {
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
        return createActiveDisplayForSpecLocked(devicePair.first, devicePair.second, resolveVirtualDisplaySpec(defaultDisplay))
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
    } catch (error: LinkageError) {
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
        return builderClass.getMethod("build").invoke(builder)
    }

    private fun hiddenCreationError(error: Throwable): DeviceError =
        DeviceError("hidden_launch_failed", unwrapInvocationTarget(error).message ?: "Hidden display creation failed.")

    @SuppressLint("WrongConstant")
    private suspend fun createActiveDisplayForSpecLocked(device: Any, reused: Boolean, spec: VirtualDisplaySpec): Result<ActiveVirtualDisplay, DeviceError> {
        val reader = ImageReader.newInstance(
            spec.width, spec.height, PixelFormat.RGBA_8888, 4,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_READ_OFTEN,
        )
        var display: VirtualDisplay? = null
        var candidate: ActiveVirtualDisplay? = null
        var created: ActiveVirtualDisplay? = null
        return try {
            val config = buildVirtualDisplayConfig(spec, reader)
            display = openVirtualDisplayWithRetryLocked(device, reused, config).getOrElse { return Result.Failure(it) }
            hideVirtualDisplayIme(display.display.displayId).handleFailure { return Result.Failure(it) }
            candidate = ActiveVirtualDisplay(display, reader, mutableFrameSignals)
            candidate.startObserving()
            created = candidate
            Result.Success(created)
        } finally {
            if (created == null) cleanupUncreatedDisplay(candidate, display, reader)
        }
    }

    private fun cleanupUncreatedDisplay(
        candidate: ActiveVirtualDisplay?,
        display: VirtualDisplay?,
        reader: ImageReader,
    ) {
        if (candidate != null) candidate.close() else releaseDisplayResources(display, reader)
    }

    private suspend fun openVirtualDisplayWithRetryLocked(device: Any, reused: Boolean, config: VirtualDisplayConfig): Result<VirtualDisplay, DeviceError> =
        when (val attempt = createVirtualDisplayOnDevice(device, config)) {
            is Result.Success -> attempt
            is Result.Failure -> retryVirtualDisplayLocked(reused, attempt.error, config)
        }

    private suspend fun retryVirtualDisplayLocked(reused: Boolean, initialError: DeviceError, config: VirtualDisplayConfig): Result<VirtualDisplay, DeviceError> {
        closeVirtualDeviceLocked()
        if (!reused) return Result.Failure(initialError)
        val fresh = createVirtualDeviceLocked().getOrElse { return Result.Failure(it) }
        storeActiveVirtualDeviceLocked(fresh).handleFailure { return Result.Failure(it) }
        return createVirtualDisplayOnDevice(fresh, config).also { if (it is Result.Failure) closeVirtualDeviceLocked() }
    }

    private suspend fun storeActiveVirtualDeviceLocked(device: Any): Result<Unit, DeviceError> {
        if (closed || !currentCoroutineContext().isActive) {
            closeDeviceQuietly(device)
            currentCoroutineContext().ensureActive()
            return gatewayClosedError()
        }
        virtualDevice = device
        return Result.Success(Unit)
    }

    private suspend fun createVirtualDisplayOnDevice(device: Any, config: VirtualDisplayConfig): Result<VirtualDisplay, DeviceError> = try {
        val raw = device.javaClass.getMethod(
            "createVirtualDisplay", VirtualDisplayConfig::class.java, Executor::class.java, VirtualDisplay.Callback::class.java,
        ).invoke(device, config, null, null)
        if (raw is VirtualDisplay) Result.Success(raw)
        else Result.Failure(DeviceError("hidden_launch_failed", "Android did not create the hidden display."))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(hiddenCreationError(error))
    } catch (error: LinkageError) {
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

    private suspend fun sendVirtualKeyEventsLocked(displayId: Int, events: List<VirtualKeyStep>): Result<Unit, DeviceError> {
        activeDisplayForIdLocked(displayId)
            ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        val keyboard = acquireVirtualKeyboardLocked(displayId).getOrElse { return Result.Failure(it) }
        return dispatchVirtualKeyEvents(keyboard, events)
    }

    private suspend fun acquireVirtualKeyboardLocked(displayId: Int): Result<Closeable, DeviceError> {
        virtualKeyboard?.let { return Result.Success(it) }
        val device = virtualDevice
            ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        val created = createVirtualKeyboardOnDevice(device, displayId).getOrElse { return Result.Failure(it) }
        return storeVirtualKeyboardLocked(created)
    }

    private suspend fun storeVirtualKeyboardLocked(created: Closeable): Result<Closeable, DeviceError> {
        if (closed || !currentCoroutineContext().isActive) {
            runQuietly(created::close)
            currentCoroutineContext().ensureActive()
            return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        }
        virtualKeyboard = created
        return Result.Success(created)
    }

    private suspend fun dispatchVirtualKeyEvents(keyboard: Closeable, events: List<VirtualKeyStep>): Result<Unit, DeviceError> {
        var completed = false
        return try {
            sendVirtualKeySteps(keyboard, events)
            completed = true
            Result.Success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            Result.Failure(virtualKeyError(error))
        } catch (error: LinkageError) {
            Result.Failure(virtualKeyError(error))
        } finally {
            if (!completed) closeVirtualKeyboardLocked()
        }
    }

    private suspend fun <T> runDisplayOperation(
        code: String,
        fallbackMessage: String,
        block: suspend () -> Result<T, DeviceError>,
    ): Result<T, DeviceError> = try {
        runDisplayOperationCatchingExceptions(code, fallbackMessage, block)
    } catch (error: LinkageError) {
        Result.Failure(displayOperationError(code, fallbackMessage, error))
    }

    private suspend fun <T> runDisplayOperationCatchingExceptions(
        code: String,
        fallbackMessage: String,
        block: suspend () -> Result<T, DeviceError>,
    ): Result<T, DeviceError> = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(displayOperationError(code, fallbackMessage, error))
    }

    private fun displayOperationError(code: String, fallbackMessage: String, error: Throwable): DeviceError =
        DeviceError(code, unwrapInvocationTarget(error).message ?: fallbackMessage)

    private fun releaseActiveDisplayLocked() {
        closeVirtualKeyboardLocked()
        val old = activeDisplay
        activeDisplay = null
        old?.close()
    }

    private fun closeVirtualKeyboardLocked() {
        val keyboard = virtualKeyboard ?: return
        virtualKeyboard = null
        runQuietly(keyboard::close)
    }

    private fun closeVirtualDeviceLocked() {
        closeVirtualKeyboardLocked()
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

    private suspend fun isGatewayClosed(): Boolean = handleLock.withLock { closed }

    private fun closedPreviewGatewayError(): Result<Unit, DeviceError> =
        Result.Failure(DeviceError("adb_failed", "Hidden display gateway is closed."))

    private fun <T> gatewayClosedError(): Result<T, DeviceError> =
        Result.Failure(DeviceError("hidden_launch_failed", "Hidden display gateway is closed."))
}
