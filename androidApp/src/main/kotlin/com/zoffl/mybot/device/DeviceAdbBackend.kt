package com.zoffl.mybot.device

import android.content.Context
import androidx.core.graphics.scale
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import java.io.File
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.*
import com.zoffl.mybot.settings.ScreenUnlockService
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import kotlin.math.abs

class DeviceAdbBackend(
    private val context: Context,
    private val credentials: ScreenUnlockService,
    private val frames: ScreenshotFrames,
    private val deviceControl: DeviceControl,
    private val hiddenApps: HiddenApps,
    private val inputLeases: AdbInputLeases,
) : DeviceBackend {
    override fun forget(owner: String) { inputLeases.revoke(owner); frames.forget(owner) }

    override suspend fun execute(owner: String, command: String, args: JsonObject): Result<JsonElement, DeviceError> {
        currentCoroutineContext().ensureActive()
        val policy = deviceControl.displayPolicy(owner).getOrElse { return Result.Failure(it) }
        DeviceActions.validate(policy, command, args).handleFailure { return Result.Failure(it) }
        if (policy == DisplayPolicy.PhysicalAllowed) credentials.requireUnlocked(owner).handleFailure { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        if (command == "intent") {
            frames.forget(owner)
            return if (policy == DisplayPolicy.VirtualOnly || args.flag("hidden").getOrElse { return Result.Failure(it) }) hiddenApps.launch(owner, args)
            else hiddenApps.launchVisible(owner, args)
        }
        return when (command) {
            "screenshot" -> screenshot(owner)
            "tap", "long-press", "swipe" -> {
                val geometry = hiddenApps.command(owner, "display").getOrElse { return Result.Failure(it) }
                val displayId = geometry.number("displayId").getOrElse { return Result.Failure(it) }
                val complete = if (geometry.containsKey("screenWidth")) geometry else hiddenApps.command(owner, "capture").getOrElse { return Result.Failure(it) }
                val rotation = complete.number("rotation").getOrElse { return Result.Failure(it) }
                val width = complete.number("screenWidth").getOrElse { return Result.Failure(it) }
                val height = complete.number("screenHeight").getOrElse { return Result.Failure(it) }
                fun point(x: String, y: String): Result<Pair<Float, Float>, DeviceError> {
                    val first = args.coordinate(x).getOrElse { return Result.Failure(it) }
                    val second = args.coordinate(y).getOrElse { return Result.Failure(it) }
                    return frames.point(owner, args["screenshotId"]?.jsonPrimitive?.contentOrNull,
                        displayId, rotation, width, height, first, second)
                }
                val first = point(if (command == "swipe") "x1" else "x", if (command == "swipe") "y1" else "y").getOrElse { return Result.Failure(it) }
                val last = if (command == "swipe") point("x2", "y2").getOrElse { return Result.Failure(it) } else first
                val default = when (command) { "tap" -> 80; "long-press" -> 650; else -> 400 }
                val duration = args.number("durationMs", default, 1, 5000).getOrElse { return Result.Failure(it) }
                hiddenApps.command(owner, command, buildJsonObject {
                    put("x", first.first); put("y", first.second); put("x2", last.first); put("y2", last.second)
                    put("durationMs", duration); put("screenWidth", width); put("screenHeight", height); put("rotation", rotation)
                })
            }
            "type", "editor-action" -> input(owner, command, args)
            "press" -> hiddenApps.command(owner, command, args)
            "wait" -> waitFor(owner, args)
            else -> Result.Failure(DeviceError("unknown_command", "Unknown device command $command"))
        }
    }

    private suspend fun input(owner: String, command: String, args: JsonObject): Result<JsonObject, DeviceError> {
        val lease = inputLeases.begin(owner)
        try {
            return hiddenApps.command(owner, command, buildJsonObject {
                args.forEach { (key, value) -> put(key, value) }
                put("inputOwner", owner); put("inputLease", lease)
            })
        } finally { inputLeases.revoke(owner, lease) }
    }

    private suspend fun screenshot(owner: String): Result<JsonObject, DeviceError> {
        val capture = hiddenApps.command(owner, "capture").getOrElse { return Result.Failure(it) }
        val displayId = capture.number("displayId").getOrElse { return Result.Failure(it) }
        val rotation = capture.number("rotation").getOrElse { return Result.Failure(it) }
        val width = capture.number("screenWidth").getOrElse { return Result.Failure(it) }
        val height = capture.number("screenHeight").getOrElse { return Result.Failure(it) }
        val imageWidth = capture.number("width").getOrElse { return Result.Failure(it) }
        val imageHeight = capture.number("height").getOrElse { return Result.Failure(it) }
        val frame = ScreenshotGeometry(UUID.randomUUID().toString(), displayId, rotation, width, height, imageWidth, imageHeight)
        val directory = File(context.filesDir, "device-control/screenshots")
        val file = File(directory, "${frame.id}.png")
        var saved = false
        try {
            captureResult({ error -> DeviceError("screenshot_failed", error.message ?: "Could not save screenshot.") }) {
                directory.mkdirs()
                directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(7)?.forEach { it.delete() }
                file.writeBytes(Base64.decode(capture.getValue("png").jsonPrimitive.content, Base64.DEFAULT))
            }.getOrElse { return Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            hiddenApps.checkAvailable(owner).handleFailure { return Result.Failure(it) }
            frames.save(owner, frame)
            saved = true
            return Result.Success(buildJsonObject {
                put("screenshotId", frame.id); put("displayId", displayId); put("rotation", frame.rotation)
                put("path", "/device-control/screenshots/${file.name}")
                put("width", frame.imageWidth); put("height", frame.imageHeight)
                put("screenWidth", frame.screenWidth); put("screenHeight", frame.screenHeight)
                put("scaleX", frame.screenWidth.toDouble() / frame.imageWidth); put("scaleY", frame.screenHeight.toDouble() / frame.imageHeight)
            })
        } finally { if (!saved) file.delete() }
    }

    private suspend fun waitFor(owner: String, args: JsonObject): Result<JsonObject, DeviceError> {
        if (!args.flag("idle").getOrElse { return Result.Failure(it) }) return Result.Failure(DeviceError("disabled", "Only idle waits are available"))
        val quiet = args.number("quietMs", 500, 50, 10000).getOrElse { return Result.Failure(it) }
        var stableAt = SystemClock.uptimeMillis()
        var previous: IntArray? = null
        do {
            val capture = hiddenApps.command(owner, "capture").getOrElse { return Result.Failure(it) }
            val bytes = captureResult({ error -> DeviceError("screenshot_failed", error.message ?: "Unreadable screenshot") }) {
                Base64.decode(capture.getValue("png").jsonPrimitive.content, Base64.DEFAULT)
            }.getOrElse { return Result.Failure(it) }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: return Result.Failure(DeviceError("screenshot_failed", "Unreadable screenshot"))
            val sample = bitmap.scale(64, 64)
            val current = IntArray(4096)
            try { sample.getPixels(current, 0, 64, 0, 0, 64, 64) }
            finally { if (sample !== bitmap) sample.recycle(); bitmap.recycle() }
            val baseline = previous
            val changed = baseline == null || current.indices.count { index ->
                val first = current[index]; val second = baseline[index]
                abs((first shr 16 and 255) - (second shr 16 and 255)) +
                    abs((first shr 8 and 255) - (second shr 8 and 255)) +
                    abs((first and 255) - (second and 255)) > 60
            } > 8
            if (changed) { previous = current; stableAt = SystemClock.uptimeMillis() }
            if (SystemClock.uptimeMillis() - stableAt >= quiet) break
            delay(100.milliseconds)
        } while (true)
        hiddenApps.command(owner, "display").handleFailure { return Result.Failure(it) }
        return Result.Success(buildJsonObject { put("idle", true) })
    }

    private fun JsonObject.number(name: String): Result<Int, DeviceError> {
        val number = get(name)?.jsonPrimitive?.intOrNull
            ?: return Result.Failure(DeviceError("adb_failed", "Android did not return display geometry"))
        return Result.Success(number)
    }

    private fun JsonObject.coordinate(name: String): Result<Float, DeviceError> {
        val number = (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull?.takeIf { it.isFinite() }
            ?: return Result.Failure(DeviceError("invalid_arguments", "Missing coordinate $name"))
        return Result.Success(number)
    }

    private fun JsonObject.flag(name: String): Result<Boolean, DeviceError> {
        val value = get(name) ?: return Result.Success(false)
        val flag = (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: return Result.Failure(DeviceError("invalid_arguments", "$name must be a boolean"))
        return Result.Success(flag)
    }

    private fun JsonObject.number(name: String, default: Int, minimum: Int, maximum: Int): Result<Int, DeviceError> {
        val value = get(name) ?: return Result.Success(default)
        val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in minimum..maximum }
            ?: return Result.Failure(DeviceError("invalid_arguments", "$name must be between $minimum and $maximum"))
        return Result.Success(number)
    }
}
