package com.zoffl.mybot.device

import android.app.ActivityManager
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.map
import android.companion.CompanionDeviceManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.net.MacAddress
import android.os.Handler
import android.os.IBinder
import android.util.DisplayMetrics
import androidx.core.net.toUri
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import java.util.concurrent.ScheduledExecutorService
import android.os.SystemClock
import android.os.Build
import android.view.Surface
import java.util.concurrent.Executor
import android.os.Process

class HiddenDisplayController(
    private val context: Context,
    private val tasks: HiddenTasks,
    private val handler: Handler,
    private val commands: ScheduledExecutorService,
    private val inputMethod: String,
    private val send: (JSONObject) -> Unit,
) : AutoCloseable {
    private val pool = HiddenDisplayPool<HiddenTarget>()
    private var idleRelease: ScheduledFuture<*>? = null
    private var virtualDevice: Any? = null
    private val ADDRESS = "02:00:00:00:4d:42"

    fun owned(owner: String): HiddenTarget? = pool.owned(owner)

    fun launchChecked(owner: String, args: JSONObject): Result<JSONObject, DeviceError> {
        pool.target?.let {
            val current = tasks.tasks().getOrElse { return Result.Failure(it) }
            if (moved(it, current).getOrElse { return Result.Failure(it) }) takeover(it)
        }
        return launch(owner, args)
    }

    fun monitor() {
        val target = pool.target ?: return
        try {
            val current = tasks.tasks().getOrElse { takeover(target); return }
            if (moved(target, current).getOrElse { takeover(target); return }) takeover(target)
            else for (task in current) {
                if (tasks.displayId(task).getOrElse { takeover(target); return } == target.displayId) target.taskIds.add(task.taskId)
            }
        } catch (error: Exception) {
            takeover(target)
        }
    }

    override fun close() {
        destroyPool()
        virtualDevice?.let { device ->
            try { device.javaClass.getMethod("close").invoke(device) } catch (ignored: Exception) { }
            virtualDevice = null
        }
    }

    private fun launch(owner: String, args: JSONObject): Result<JSONObject, DeviceError> {
        var launched = false
        try {
            val intent = HiddenIntents.parse(context, args).getOrElse { return Result.Failure(it) }
            val resolved = intent.resolveActivity(context.packageManager) ?: return Result.Failure(DeviceError("hidden_launch_failed", "No app can open the hidden intent."))
            val continuing = pool.owned(owner) != null
            val target = pool.acquire(owner, ::createDisplay).getOrElse { return Result.Failure(it) }
            cancelIdleRelease()
            clearFrame(target)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or if (continuing) 0 else Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            HiddenShell.command("am", "start", "-W", "--display", target.displayId.toString(), intent.toUri(Intent.URI_INTENT_SCHEME)).handleFailure { return Result.Failure(it) }
            val deadline = SystemClock.uptimeMillis() + 5000
            while (SystemClock.uptimeMillis() < deadline) {
                for (task in tasks.tasks().getOrElse { return Result.Failure(it) }) {
                    if (tasks.displayId(task).getOrElse { return Result.Failure(it) } != target.displayId) continue
                    target.taskIds.add(task.taskId)
                    if (task.topActivity != null && task.topActivity!!.packageName == resolved.packageName) {
                        target.taskId = task.taskId
                        val result = describe(target).getOrElse { return Result.Failure(it) }
                        launched = true
                        return Result.Success(result.put("hidden", true))
                    }
                }
                Thread.sleep(50)
            }
            return Result.Failure(DeviceError("hidden_launch_failed", "Android did not start the app on the hidden display."))
        } catch (error: Exception) {
            return Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden app launch failed."))
        } finally { if (!launched) releaseOwner(owner) }
    }

    private fun clearFrame(target: HiddenTarget) {
        synchronized(target) {
            target.captureAfter = System.nanoTime()
            target.frame?.recycle()
            target.frame = null
        }
    }

    private fun cancelIdleRelease() {
        idleRelease?.cancel(false)
        idleRelease = null
    }

    fun releaseOwner(owner: String) {
        if (!pool.release(owner, SystemClock.elapsedRealtime())) return
        clearFrame(pool.target!!)
        cancelIdleRelease()
        scheduleIdleRelease(pool.generation)
    }

    private fun scheduleIdleRelease(generation: Long) {
        val delay = maxOf(0L, pool.idleDeadline - SystemClock.elapsedRealtime())
        idleRelease = commands.schedule({
            val expired = pool.expire(generation, SystemClock.elapsedRealtime())
            if (expired != null) {
                idleRelease = null
                release(expired)
            } else if (pool.generation == generation && pool.owner == null && pool.target != null) scheduleIdleRelease(generation)
        }, delay, TimeUnit.MILLISECONDS)
    }

    fun destroyPool() {
        cancelIdleRelease()
        pool.destroy()?.let(::release)
    }

    fun takeover(target: HiddenTarget) {
        target.takenOver = true
        val owner = pool.owner
        if (owner != null) {
            try { send(JSONObject().put("event", "takeover").put("owner", owner)) } catch (ignored: Exception) { }
        }
        destroyPool()
    }

    private fun createDisplay(): Result<HiddenTarget, DeviceError> {
        try {
            if (virtualDevice == null) {
                val association = association().getOrElse { return Result.Failure(it) }
                val managerClass = Class.forName("android.companion.virtual.VirtualDeviceManager")
                val serviceClass = Class.forName("android.companion.virtual.IVirtualDeviceManager")
                val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "virtualdevice") as IBinder?
                    ?: return Result.Failure(DeviceError("hidden_launch_failed", "Hidden apps require Android virtual device support."))
                val service = Class.forName($$"android.companion.virtual.IVirtualDeviceManager$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                val manager = managerClass.getConstructor(serviceClass, Context::class.java).newInstance(service, context)
                val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
                val builderClass = Class.forName($$"android.companion.virtual.VirtualDeviceParams$Builder")
                val builder = builderClass.getConstructor().newInstance()
                builderClass.getMethod("setLockState", Int::class.javaPrimitiveType).invoke(builder, 1)
                if (Build.VERSION.SDK_INT >= 35) builderClass.getMethod("setInputMethodComponent", ComponentName::class.java)
                    .invoke(builder, ComponentName.unflattenFromString(inputMethod))
                val params = builderClass.getMethod("build").invoke(builder)
                virtualDevice = managerClass.getMethod("createVirtualDevice", Int::class.javaPrimitiveType, paramsClass).invoke(manager, association, params)
            }
            val metrics = context.resources.displayMetrics
            val width = maxOf(320, metrics.widthPixels)
            val height = maxOf(480, metrics.heightPixels)
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            var display: VirtualDisplay? = null
            try {
                val flags = 1 or 8 or 1024 or 16384 or 256
                val device = virtualDevice!!
                display = device.javaClass.getMethod("createVirtualDisplay",
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Surface::class.java, Int::class.javaPrimitiveType,
                    Executor::class.java, VirtualDisplay.Callback::class.java).invoke(device,
                    width, height, metrics.densityDpi, reader.surface, flags, null, null) as VirtualDisplay
                val windowBinder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "window") as IBinder?
                val windows = Class.forName($$"android.view.IWindowManager$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, windowBinder)
                Class.forName("android.view.IWindowManager").getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(windows, display.display.displayId, 0)
                val target = HiddenTarget(display, reader)
                reader.setOnImageAvailableListener({ source ->
                    synchronized(target) {
                        if (target.released) return@setOnImageAvailableListener
                        source.acquireLatestImage()?.use { image ->
                            if (image.timestamp < target.captureAfter) return@setOnImageAvailableListener
                            val plane = image.planes[0]
                            val buffer = plane.buffer
                            val widthPixels = image.width
                            val heightPixels = image.height
                            val pixels = IntArray(widthPixels * heightPixels)
                            for (y in 0 until heightPixels) for (x in 0 until widthPixels) {
                                val at = y * plane.rowStride + x * plane.pixelStride
                                pixels[y * widthPixels + x] = ((buffer.get(at + 3).toInt() and 255) shl 24) or
                                    ((buffer.get(at).toInt() and 255) shl 16) or
                                    ((buffer.get(at + 1).toInt() and 255) shl 8) or (buffer.get(at + 2).toInt() and 255)
                            }
                            val frame = Bitmap.createBitmap(pixels, widthPixels, heightPixels, Bitmap.Config.ARGB_8888)
                            val old = target.frame
                            target.frame = frame
                            target.frameAt = image.timestamp
                            old?.recycle()
                        }
                    }
                }, handler)
                return Result.Success(target)
            } catch (error: Exception) {
                reader.use { display?.release() }
                return Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden display creation failed."))
            }
        } catch (error: Exception) {
            return Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden display creation failed."))
        }
    }

    private fun release(target: HiddenTarget) {
        synchronized(target) {
            target.released = true
            target.frame?.recycle()
            target.frame = null
        }
        try {
            target.reader.setOnImageAvailableListener(null, null)
        } finally {
            try { target.display.release() } finally { target.reader.close() }
        }
    }

    private fun association(): Result<Int, DeviceError> {
        val user = Process.myUid() / 100000
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
        val existing = ownAssociation(manager)
        if (existing >= 0) return Result.Success(existing)
        HiddenShell.command("cmd", "companiondevice", "associate", user.toString(), "com.android.shell", ADDRESS,
            "android.app.role.COMPANION_DEVICE_APP_STREAMING", "true").handleFailure { return Result.Failure(it) }
        val created = ownAssociation(manager)
        if (created < 0) return Result.Failure(DeviceError("hidden_launch_failed", "Android could not authorize the hidden virtual device."))
        return Result.Success(created)
    }

    private fun ownAssociation(manager: CompanionDeviceManager): Int {
        val address = MacAddress.fromString(ADDRESS)
        for (association in manager.myAssociations) {
            if (address == association.deviceMacAddress) return association.id
        }
        return -1
    }

    private fun moved(target: HiddenTarget, currentTasks: List<ActivityManager.RunningTaskInfo>): Result<Boolean, DeviceError> {
        for (task in currentTasks) {
            if (target.taskIds.contains(task.taskId) && tasks.displayId(task).getOrElse { return Result.Failure(it) } != target.displayId) return Result.Success(true)
        }
        return Result.Success(false)
    }

    fun guard(target: HiddenTarget): Result<Unit, DeviceError> {
        val current = tasks.tasks().getOrElse { return Result.Failure(it) }
        if (target.takenOver || moved(target, current).getOrElse { return Result.Failure(it) }) {
            takeover(target)
            return Result.Failure(DeviceError("user_takeover", "user_takeover"))
        }
        for (task in current) if (tasks.displayId(task).getOrElse { return Result.Failure(it) } == target.displayId) return Result.Success(Unit)
        return Result.Failure(DeviceError("hidden_target_required", "hidden_target_required"))
    }

    fun describe(target: HiddenTarget): Result<JSONObject, DeviceError> = geometry(target.displayId).map { it.put("taskId", target.taskId) }

    private fun geometry(displayId: Int): Result<JSONObject, DeviceError> {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        return Result.Success(JSONObject().put("displayId", displayId).put("rotation", display.rotation).put("screenWidth", metrics.widthPixels).put("screenHeight", metrics.heightPixels))
    }

}
