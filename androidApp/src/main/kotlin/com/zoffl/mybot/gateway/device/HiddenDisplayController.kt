package com.zoffl.mybot.gateway.device

import android.app.ActivityManager
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import android.companion.CompanionDeviceManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.net.MacAddress
import android.os.Handler
import android.os.IBinder
import android.util.DisplayMetrics
import java.io.Closeable
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import java.util.concurrent.ScheduledExecutorService
import android.os.SystemClock
import android.os.Build
import android.view.Surface
import java.util.concurrent.Executor
import android.os.Process
import com.zoffl.mybot.stateful.device.HiddenDisplayPool
import com.zoffl.mybot.stateful.device.HiddenTarget

class HiddenDisplayController(
    private val context: Context,
    private val tasks: HiddenTasks,
    private val handler: Handler,
    private val commands: ScheduledExecutorService,
    private val inputMethod: String,
    private val send: (JSONObject) -> Unit,
    private val runShell: (Array<out String>) -> Result<String, DeviceError> = HiddenShell::command,
) : Closeable {
    private val pool = HiddenDisplayPool<HiddenTarget>()
    private var idleRelease: ScheduledFuture<*>? = null
    private var virtualDevice: Any? = null
    private val associationAddress = "02:00:00:00:4d:42"

    fun owned(owner: String): HiddenTarget? = pool.owned(owner)

    fun owned(owner: String, generation: Long): HiddenTarget? =
        pool.owned(owner)?.takeIf { pool.state.value.generation == generation }

    fun launchChecked(owner: String, args: JSONObject): Result<JSONObject, DeviceError> {
        pool.useTarget { target ->
            val current = tasks.tasks().getOrElse { return@useTarget Result.Failure(it) }
            if (moved(target, current).getOrElse { return@useTarget Result.Failure(it) }) takeover(target)
            Result.Success(Unit)
        }?.handleFailure { return Result.Failure(it) }
        return launch(owner, args)
    }

    fun monitor() {
        pool.withTarget { target ->
            try {
                val current = tasks.tasks().getOrElse { takeover(target); return@withTarget }
                if (moved(target, current).getOrElse { takeover(target); return@withTarget }) takeover(target)
                else for (task in current) {
                    if (tasks.displayId(task).getOrElse { takeover(target); return@withTarget } == target.state.value.displayId) target.recordTask(task.taskId)
                }
            } catch (error: Exception) {
                takeover(target)
            }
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
            val replacesTask = intent.flags and (Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0
            val sameActivity = continuing && !replacesTask && tasks.tasks().getOrElse { return Result.Failure(it) }.any { task ->
                task.taskId == target.state.value.taskId && task.topActivity == resolved &&
                    tasks.displayId(task).getOrElse { return Result.Failure(it) } == target.state.value.displayId
            }
            if (!sameActivity) clearFrame(target)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or if (continuing) 0 else Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            runShell(arrayOf("am", "start", "-W", "--display", target.state.value.displayId.toString(), intent.toUri(Intent.URI_INTENT_SCHEME))).handleFailure { return Result.Failure(it.copy(code = "hidden_launch_failed")) }
            val deadline = SystemClock.uptimeMillis() + 5000
            while (SystemClock.uptimeMillis() < deadline) {
                for (task in tasks.tasks().getOrElse { return Result.Failure(it) }) {
                    if (tasks.displayId(task).getOrElse { return Result.Failure(it) } != target.state.value.displayId) continue
                    target.recordTask(task.taskId)
                    if (task.topActivity != null && task.topActivity!!.packageName == resolved.packageName) {
                        target.recordTask(task.taskId, selected = true)
                        val result = describe(target).getOrElse { return Result.Failure(it) }
                        launched = true
                        return Result.Success(result.put("hidden", true).put("generation", pool.state.value.generation))
                    }
                }
                Thread.sleep(50)
            }
            return Result.Failure(DeviceError("hidden_launch_failed", "Android did not start the app on the hidden display."))
        } catch (error: Exception) {
            return Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden app launch failed."))
        } finally { if (!launched) releaseOwner(owner) }
    }

    private fun clearFrame(target: HiddenTarget) = target.clearFrame()

    private fun cancelIdleRelease() {
        idleRelease?.cancel(false)
        idleRelease = null
    }

    fun releaseOwner(owner: String) {
        if (!pool.release(owner, SystemClock.elapsedRealtime())) return
        pool.withTarget(::clearFrame)
        cancelIdleRelease()
        scheduleIdleRelease(pool.state.value.generation)
    }

    private fun scheduleIdleRelease(generation: Long) {
        val delay = maxOf(0L, pool.state.value.idleDeadline - SystemClock.elapsedRealtime())
        idleRelease = commands.schedule({
            val expired = pool.expire(generation, SystemClock.elapsedRealtime())
            if (expired != null) {
                idleRelease = null
                release(expired)
            } else if (pool.state.value.generation == generation && pool.state.value.owner == null && pool.state.value.hasTarget) scheduleIdleRelease(generation)
        }, delay, TimeUnit.MILLISECONDS)
    }

    fun destroyPool() {
        cancelIdleRelease()
        pool.destroy()?.let(::release)
    }

    fun takeover(target: HiddenTarget) {
        target.takeOver()
        val current = pool.state.value
        val owner = current.owner
        if (owner != null) {
            try { send(JSONObject().put("event", "takeover").put("owner", owner).put("generation", current.generation)) } catch (ignored: Exception) { }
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
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4)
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
                target.observeFrames(handler)
                return Result.Success(target)
            } catch (error: Exception) {
                reader.use { display?.release() }
                return Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden display creation failed."))
            }
        } catch (error: Exception) {
            return Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden display creation failed."))
        }
    }

    private fun release(target: HiddenTarget) = target.close()

    private fun association(): Result<Int, DeviceError> {
        val user = Process.myUid() / 100000
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
        val existing = ownAssociation(manager)
        if (existing >= 0) return Result.Success(existing)
        runShell(arrayOf("cmd", "companiondevice", "associate", user.toString(), "com.android.shell", associationAddress,
            "android.app.role.COMPANION_DEVICE_APP_STREAMING", "true")).handleFailure { return Result.Failure(it) }
        val created = ownAssociation(manager)
        if (created < 0) return Result.Failure(DeviceError("hidden_launch_failed", "Android could not authorize the hidden virtual device."))
        return Result.Success(created)
    }

    private fun ownAssociation(manager: CompanionDeviceManager): Int {
        val address = MacAddress.fromString(associationAddress)
        for (association in manager.myAssociations) {
            if (address == association.deviceMacAddress) return association.id
        }
        return -1
    }

    private fun moved(target: HiddenTarget, currentTasks: List<ActivityManager.RunningTaskInfo>): Result<Boolean, DeviceError> {
        for (task in currentTasks) {
            if (target.state.value.taskIds.contains(task.taskId) && tasks.displayId(task).getOrElse { return Result.Failure(it) } != target.state.value.displayId) return Result.Success(true)
        }
        return Result.Success(false)
    }

    fun guard(target: HiddenTarget): Result<Unit, DeviceError> {
        val current = tasks.tasks().getOrElse { return Result.Failure(it) }
        if (target.state.value.takenOver || moved(target, current).getOrElse { return Result.Failure(it) }) {
            takeover(target)
            return Result.Failure(DeviceError("user_takeover", "user_takeover"))
        }
        for (task in current) if (tasks.displayId(task).getOrElse { return Result.Failure(it) } == target.state.value.displayId) return Result.Success(Unit)
        return Result.Failure(DeviceError("hidden_target_required", "hidden_target_required"))
    }

    fun describe(target: HiddenTarget): Result<JSONObject, DeviceError> = geometry(target.state.value.displayId).map { it.put("taskId", target.state.value.taskId) }

    private fun geometry(displayId: Int): Result<JSONObject, DeviceError> {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        return Result.Success(JSONObject().put("displayId", displayId).put("rotation", display.rotation).put("screenWidth", metrics.widthPixels).put("screenHeight", metrics.heightPixels))
    }

}
