package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.primitive
import android.content.Context
import android.os.SystemClock
import android.util.Base64
import java.io.File
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.*
import com.zoffl.mybot.gateway.settings.ScreenUnlockService
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.stateful.device.AdbInputLeases

class DeviceAdbBackend(
    private val context: Context,
    private val credentials: ScreenUnlockService,
    private val frames: ScreenshotFrames,
    private val hiddenApps: HiddenApps,
    private val inputLeases: AdbInputLeases,
) {
    fun forget(owner: String) { inputLeases.revoke(owner); frames.forget(owner) }

    suspend fun execute(owner: String, policy: DisplayPolicy, command: String, args: JsonObject): Result<JsonElement, DeviceError> {
        currentCoroutineContext().ensureActive()
        val action = DeviceActions.validate(policy, command, args).getOrElse { return Result.Failure(it) }
        val display = if (action == DeviceAction.Intent) {
            if (policy == DisplayPolicy.VirtualOnly || args["hidden"]?.jsonPrimitive?.boolean == true) ActionDisplay.Hidden else ActionDisplay.Physical
        } else hiddenApps.resolveDisplay(owner, policy).getOrElse { return Result.Failure(it) }
        if (display == ActionDisplay.Physical) credentials.requireUnlocked(owner).handleFailure { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        return when (action) {
            DeviceAction.Intent -> {
                frames.forget(owner)
                if (display == ActionDisplay.Hidden) hiddenApps.launch(owner, policy, args)
                else hiddenApps.launchVisible(owner, policy, args)
            }
            DeviceAction.Screenshot -> screenshot(owner, policy)
            DeviceAction.Tap, DeviceAction.LongPress, DeviceAction.Swipe -> {
                val geometry = hiddenApps.command(owner, policy, "display").getOrElse { return Result.Failure(it) }
                val displayId = geometry.number("displayId").getOrElse { return Result.Failure(it) }
                val rotation = geometry.number("rotation").getOrElse { return Result.Failure(it) }
                val width = geometry.number("screenWidth").getOrElse { return Result.Failure(it) }
                val height = geometry.number("screenHeight").getOrElse { return Result.Failure(it) }
                fun point(x: String, y: String): Result<Pair<Float, Float>, DeviceError> {
                    val first = args.getValue(x).jsonPrimitive.float
                    val second = args.getValue(y).jsonPrimitive.float
                    return frames.point(owner, args.primitive("screenshotId")?.contentOrNull,
                        displayId, rotation, width, height, first, second)
                }
                val first = point(if (command == "swipe") "x1" else "x", if (command == "swipe") "y1" else "y").getOrElse { return Result.Failure(it) }
                val last = if (command == "swipe") point("x2", "y2").getOrElse { return Result.Failure(it) } else first
                val default = when (command) { "tap" -> 80; "long-press" -> 650; else -> 400 }
                val duration = args["durationMs"]?.jsonPrimitive?.int ?: default
                hiddenApps.command(owner, policy, action.command, buildJsonObject {
                    put("x", first.first); put("y", first.second); put("x2", last.first); put("y2", last.second)
                    put("durationMs", duration); put("screenWidth", width); put("screenHeight", height); put("rotation", rotation)
                })
            }
            DeviceAction.Type, DeviceAction.EditorAction -> input(owner, policy, action.command, args)
            DeviceAction.Press -> hiddenApps.command(owner, policy, action.command, args)
            DeviceAction.Wait -> waitFor(owner, policy, args)
        }
    }

    private suspend fun input(owner: String, policy: DisplayPolicy, command: String, args: JsonObject): Result<JsonObject, DeviceError> {
        val lease = inputLeases.begin(owner)
        try {
            return hiddenApps.command(owner, policy, command, buildJsonObject {
                args.forEach { (key, value) -> put(key, value) }
                put("inputOwner", owner); put("inputLease", lease.token); put("inputDeadline", lease.expiresAt)
            })
        } finally { inputLeases.revoke(owner, lease.token) }
    }

    private suspend fun screenshot(owner: String, policy: DisplayPolicy): Result<JsonObject, DeviceError> {
        val capture = hiddenApps.command(owner, policy, "capture").getOrElse { return Result.Failure(it) }
        val displayId = capture.number("displayId").getOrElse { return Result.Failure(it) }
        val rotation = capture.number("rotation").getOrElse { return Result.Failure(it) }
        val width = capture.number("screenWidth").getOrElse { return Result.Failure(it) }
        val height = capture.number("screenHeight").getOrElse { return Result.Failure(it) }
        val imageWidth = capture.number("width").getOrElse { return Result.Failure(it) }
        val imageHeight = capture.number("height").getOrElse { return Result.Failure(it) }
        val frame = ScreenshotGeometry(UUID.randomUUID().toString(), displayId, rotation, width, height, imageWidth, imageHeight)
        val directory = File(context.filesDir, "device-control/screenshots")
        var allocatedFile: File? = null
        var saved = false
        try {
            val file = captureResult({ error -> DeviceError("screenshot_failed", error.message ?: "Could not save screenshot.") }) {
                directory.mkdirs()
                directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(7)?.forEach { it.delete() }
                File.createTempFile("capture-", ".png", directory).also { file ->
                    allocatedFile = file
                    file.writeBytes(Base64.decode(capture.getValue("png").jsonPrimitive.content, Base64.DEFAULT))
                }
            }.getOrElse { return Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            hiddenApps.checkAvailable(owner, policy).handleFailure { return Result.Failure(it) }
            frames.save(owner, frame)
            saved = true
            return Result.Success(buildJsonObject {
                put("screenshotId", frame.id); put("displayId", displayId); put("rotation", frame.rotation)
                put("path", "/device-control/screenshots/${file.name}")
                put("width", frame.imageWidth); put("height", frame.imageHeight)
                put("screenWidth", frame.screenWidth); put("screenHeight", frame.screenHeight)
                put("scaleX", frame.screenWidth.toDouble() / frame.imageWidth); put("scaleY", frame.screenHeight.toDouble() / frame.imageHeight)
            })
        } finally { if (!saved) allocatedFile?.delete() }
    }

    private suspend fun waitFor(owner: String, policy: DisplayPolicy, args: JsonObject): Result<JsonObject, DeviceError> {
        val quiet = args["quietMs"]?.jsonPrimitive?.int ?: 500
        var stableAt = SystemClock.uptimeMillis()
        var previous: IntArray? = null
        do {
            val capture = hiddenApps.command(owner, policy, "capture").getOrElse { return Result.Failure(it) }
            val current = captureResult({ error -> DeviceError("screenshot_failed", error.message ?: "Unreadable screenshot") }) {
                capture.getValue("png").jsonPrimitive.content
            }.flatMap(::sampleScreenshot).getOrElse { return Result.Failure(it) }
            val baseline = previous
            val changed = baseline == null || screenshotSamplesDiffer(current, baseline)
            if (changed) { previous = current; stableAt = SystemClock.uptimeMillis() }
            if (SystemClock.uptimeMillis() - stableAt >= quiet) break
            delay(100.milliseconds)
        } while (true)
        hiddenApps.command(owner, policy, "display").handleFailure { return Result.Failure(it) }
        return Result.Success(buildJsonObject { put("idle", true) })
    }

    private fun JsonObject.number(name: String): Result<Int, DeviceError> {
        val number = (this[name] as? JsonPrimitive)?.intOrNull
            ?: return Result.Failure(DeviceError("adb_failed", "Android did not return display geometry"))
        return Result.Success(number)
    }

}
