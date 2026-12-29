package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.companion.CompanionDeviceManager
import android.companion.virtual.VirtualDeviceManager
import android.content.ComponentName
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.ImageReader
import android.net.MacAddress
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Process
import android.util.DisplayMetrics
import android.view.Display
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executor
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

private const val DEFAULT_VIRTUAL_WIDTH = 720
private const val DEFAULT_VIRTUAL_HEIGHT = 1280
private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
private const val ASSOCIATION_PROFILE = "android.app.role.COMPANION_DEVICE_APP_STREAMING"
private const val VIRTUAL_DISPLAY_NAME = "com.zoffl.android.bot.HiddenDisplay"

class HiddenVirtualDisplayFactory(
    private val context: Context,
    private val handler: Handler,
    private val inputMethod: String,
    private val shell: HiddenShell,
) {
    private var virtualDevice: Any? = null
    private val associationAddress = "02:00:00:00:4d:42"

    private data class VirtualDisplaySpec(val width: Int, val height: Int, val densityDpi: Int)

    @SuppressLint("WrongConstant")
    suspend fun createDisplay(onFrame: () -> Unit): Result<HiddenDisplayTarget, DeviceError> = try {
        createDisplayForDefault(onFrame)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(hiddenDisplayCreationError(error))
    }

    fun closeVirtualDevice() {
        val device = virtualDevice ?: return
        virtualDevice = null
        captureResult({}) { device.javaClass.getMethod("close").invoke(device) }.handleFailure { }
    }

    private fun hiddenDisplayCreationError(error: Exception): DeviceError =
        DeviceError("hidden_launch_failed", error.message ?: "Hidden display creation failed.")

    private suspend fun createDisplayForDefault(onFrame: () -> Unit): Result<HiddenDisplayTarget, DeviceError> {
        val defaultDisplay = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        return createDisplayWithDevice(defaultDisplay, onFrame)
    }

    private suspend fun createDisplayWithDevice(
        defaultDisplay: Display,
        onFrame: () -> Unit,
    ): Result<HiddenDisplayTarget, DeviceError> =
        when (val devicePair = acquireVirtualDevice()) {
            is Result.Success -> createTargetForSpec(
                devicePair.value.first,
                devicePair.value.second,
                virtualDisplaySpec(defaultDisplay),
                onFrame,
            )
            is Result.Failure -> devicePair
        }

    private suspend fun acquireVirtualDevice(): Result<Pair<Any, Boolean>, DeviceError> {
        val existing = virtualDevice
        if (existing != null) return Result.Success(existing to true)
        val fresh = createVirtualDevice().getOrElse { return Result.Failure(it) }
        virtualDevice = fresh
        return Result.Success(fresh to false)
    }

    private suspend fun createVirtualDevice(): Result<Any, DeviceError> {
        return try {
            val association = resolveAssociation().getOrElse { return Result.Failure(it) }
            buildVirtualDevice(association)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(hiddenCreationError(error))
        }
    }

    @SuppressLint("PrivateApi")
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
                .invoke(builder, ComponentName.unflattenFromString(inputMethod))
        }
        return builderClass.getMethod("build").invoke(builder)
    }

    private fun hiddenCreationError(error: Exception): DeviceError {
        val cause = if (error is InvocationTargetException) error.targetException ?: error else error
        return DeviceError("hidden_launch_failed", cause.message ?: "Hidden display creation failed.")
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

    private fun virtualDisplaySpec(defaultDisplay: Display): VirtualDisplaySpec {
        val metrics = DisplayMetrics().also(defaultDisplay::getRealMetrics)
        val sourceWidth = positiveOrDefault(metrics.widthPixels, DEFAULT_VIRTUAL_WIDTH)
        val sourceHeight = positiveOrDefault(metrics.heightPixels, DEFAULT_VIRTUAL_HEIGHT)
        val sourceDensity = positiveOrDefault(metrics.densityDpi, DisplayMetrics.DENSITY_DEFAULT)
        val scale = hiddenScreenshotScale(sourceWidth, sourceHeight)
        val width = (sourceWidth * scale).roundToInt()
        val height = (sourceHeight * scale).roundToInt()
        val densityDpi = (sourceDensity * scale).roundToInt().coerceAtLeast(1)
        return VirtualDisplaySpec(width, height, densityDpi)
    }

    private fun positiveOrDefault(value: Int, fallback: Int): Int = if (value > 0) value else fallback

    @SuppressLint("WrongConstant")
    private suspend fun createTargetForSpec(
        device: Any,
        reused: Boolean,
        spec: VirtualDisplaySpec,
        onFrame: () -> Unit,
    ): Result<HiddenDisplayTarget, DeviceError> {
        val reader = newDisplayImageReader(spec)
        var display: VirtualDisplay? = null
        var created: HiddenDisplayTarget? = null
        return try {
            val config = buildDisplayConfig(spec, reader)
            display = openVirtualDisplayWithRetry(device, reused, config).getOrElse { return Result.Failure(it) }
            created = newObservedTarget(display, reader, onFrame)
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

    private suspend fun openVirtualDisplayWithRetry(
        device: Any,
        reused: Boolean,
        config: VirtualDisplayConfig,
    ): Result<VirtualDisplay, DeviceError> = when (val attempt = createVirtualDisplayOnDevice(device, config)) {
        is Result.Success -> attempt
        is Result.Failure -> retryVirtualDisplay(reused, attempt.error, config)
    }

    private suspend fun retryVirtualDisplay(
        reused: Boolean,
        initialError: DeviceError,
        config: VirtualDisplayConfig,
    ): Result<VirtualDisplay, DeviceError> {
        closeVirtualDevice()
        if (!reused) return Result.Failure(initialError)
        val fresh = createVirtualDevice().getOrElse { return Result.Failure(it) }
        virtualDevice = fresh
        return createVirtualDisplayOnDevice(fresh, config).also {
            if (it is Result.Failure) closeVirtualDevice()
        }
    }

    private fun newObservedTarget(
        display: VirtualDisplay,
        reader: ImageReader,
        onFrame: () -> Unit,
    ): HiddenDisplayTarget = HiddenDisplayTarget(display, reader).also {
        it.observeFrames(handler, onFrame)
    }

    private fun releaseDisplayResources(display: VirtualDisplay?, reader: ImageReader) {
        display?.let { captureResult({}) { it.release() }.handleFailure { } }
        captureResult({}) { reader.close() }.handleFailure { }
    }

    private suspend fun resolveAssociation(): Result<Int, DeviceError> {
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
}
