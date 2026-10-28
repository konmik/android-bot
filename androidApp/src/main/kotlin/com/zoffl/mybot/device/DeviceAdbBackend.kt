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

internal class DeviceAdbBackend(
    private val context: Context,
    private val credentials: ScreenUnlockService,
    private val frames: ScreenshotFrames,
) : DeviceBackend {

    override fun forget(owner: String) { AdbInputLeases.revoke(owner); frames.forget(owner) }

    override suspend fun execute(owner: String, command: String, args: JsonObject): JsonElement {
        currentCoroutineContext().ensureActive()
        if (listOf("ref", "text", "description", "resourceId", "until").any(args::containsKey)) {
            throw DeviceFailure("disabled", "Selectors are disabled. Use the phone screenshot tool.")
        }
        val policy = DeviceControl.displayPolicy(owner)
        DeviceActions.validate(policy, command, args)
        if (policy == DisplayPolicy.PhysicalAllowed) credentials.requireUnlocked(owner)
        currentCoroutineContext().ensureActive()
        if (command == "intent") {
            validateIntent(args)
            frames.forget(owner)
            return if (policy == DisplayPolicy.VirtualOnly || args.flag("hidden")) HiddenApps.launch(owner, args)
            else HiddenApps.launchVisible(owner, args)
        }
        return when (command) {
            "screenshot" -> screenshot(owner)
            "tap", "long-press", "swipe" -> {
                val geometry = HiddenApps.command(owner, "display")
                val displayId = geometry.number("displayId")
                val complete = if (geometry.containsKey("screenWidth")) geometry else HiddenApps.command(owner, "capture")
                fun point(x: String, y: String): Pair<Float, Float> = frames.point(owner,
                    args["screenshotId"]?.jsonPrimitive?.contentOrNull, displayId,
                    complete.number("rotation"), complete.number("screenWidth"), complete.number("screenHeight"),
                    args.coordinate(x), args.coordinate(y))
                val first = point(if (command == "swipe") "x1" else "x", if (command == "swipe") "y1" else "y")
                val last = if (command == "swipe") point("x2", "y2") else first
                val default = when (command) { "tap" -> 80; "long-press" -> 650; else -> 400 }
                val duration = args.number("durationMs", default, 1, 5000)
                HiddenApps.command(owner, command, buildJsonObject {
                    put("x", first.first); put("y", first.second); put("x2", last.first); put("y2", last.second)
                    put("durationMs", duration)
                    put("screenWidth", complete.number("screenWidth")); put("screenHeight", complete.number("screenHeight")); put("rotation", complete.number("rotation"))
                })
            }
            "type" -> {
                if ((args["value"] as? JsonPrimitive)?.isString != true) throw DeviceFailure("invalid_arguments", "type requires value")
                input(owner, command, args)
            }
            "editor-action" -> {
                if (args.containsKey("action")) throw DeviceFailure("invalid_arguments", "editor-action invokes the element's current IME action")
                input(owner, command, args)
            }
            "press" -> {
                if ((args["action"] as? JsonPrimitive)?.isString != true) throw DeviceFailure("invalid_arguments", "press requires action")
                HiddenApps.command(owner, command, args)
            }
            "wait" -> waitFor(owner, args)
            else -> throw DeviceFailure("unknown_command", "Unknown device command $command")
        }
    }

    private suspend fun input(owner: String, command: String, args: JsonObject): JsonObject {
        val lease = AdbInputLeases.begin(owner)
        try {
            return HiddenApps.command(owner, command, buildJsonObject {
                args.forEach { (key, value) -> put(key, value) }
                put("inputOwner", owner); put("inputLease", lease)
            })
        } finally { AdbInputLeases.revoke(owner, lease) }
    }

    private fun validateIntent(args: JsonObject) {
        for (name in listOf("uri", "action", "data", "type", "package", "component")) {
            if (args.containsKey(name) && (args[name] as? JsonPrimitive)?.isString != true) throw DeviceFailure("invalid_arguments", "$name must be a string")
        }
        args["component"]?.jsonPrimitive?.content?.let {
            if (android.content.ComponentName.unflattenFromString(it) == null) throw DeviceFailure("invalid_arguments", "Invalid intent component")
        }
        args["categories"]?.let { value ->
            val categories = value as? JsonArray ?: throw DeviceFailure("invalid_arguments", "categories must be an array")
            if (categories.any { (it as? JsonPrimitive)?.isString != true }) throw DeviceFailure("invalid_arguments", "Each category must be a string")
        }
        args["extras"]?.let { value ->
            val extras = value as? JsonObject ?: throw DeviceFailure("invalid_arguments", "extras must be an object")
            if (extras.values.any { it !is JsonPrimitive }) throw DeviceFailure("invalid_arguments", "Intent extras must be primitive values")
        }
    }

    private suspend fun screenshot(owner: String): JsonObject {
        val capture = HiddenApps.command(owner, "capture")
        val displayId = capture.number("displayId")
        val frame = ScreenshotGeometry(UUID.randomUUID().toString(), displayId, capture.number("rotation"),
            capture.number("screenWidth"), capture.number("screenHeight"), capture.number("width"), capture.number("height"))
        val directory = File(context.filesDir, "device-control/screenshots").apply { mkdirs() }
        directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(7)?.forEach { it.delete() }
        val file = File(directory, "${frame.id}.png")
        file.writeBytes(Base64.decode(capture.getValue("png").jsonPrimitive.content, Base64.DEFAULT))
        try {
            currentCoroutineContext().ensureActive()
            HiddenApps.check(owner)
            frames.save(owner, frame)
            return buildJsonObject {
                put("screenshotId", frame.id); put("displayId", displayId); put("rotation", frame.rotation)
                put("path", "/device-control/screenshots/${file.name}")
                put("width", frame.imageWidth); put("height", frame.imageHeight)
                put("screenWidth", frame.screenWidth); put("screenHeight", frame.screenHeight)
                put("scaleX", frame.screenWidth.toDouble() / frame.imageWidth); put("scaleY", frame.screenHeight.toDouble() / frame.imageHeight)
            }
        } catch (error: Throwable) { file.delete(); throw error }
    }

    private suspend fun waitFor(owner: String, args: JsonObject): JsonObject {
        if (!args.flag("idle")) throw DeviceFailure("disabled", "Only idle waits are available")
        val quiet = args.number("quietMs", 500, 50, 10000)
        var stableAt = SystemClock.uptimeMillis()
        var previous: IntArray? = null
        do {
            val bytes = Base64.decode(HiddenApps.command(owner, "capture").getValue("png").jsonPrimitive.content, Base64.DEFAULT)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw DeviceFailure("screenshot_failed", "Unreadable screenshot")
            val sample = bitmap.scale(64, 64)
            val current = IntArray(4096)
            try { sample.getPixels(current, 0, 64, 0, 0, 64, 64) }
            finally { if (sample !== bitmap) sample.recycle(); bitmap.recycle() }
            val baseline = previous
            val changed = baseline == null || current.indices.count { index ->
                val first = current[index]; val second = baseline[index]
                kotlin.math.abs((first shr 16 and 255) - (second shr 16 and 255)) +
                    kotlin.math.abs((first shr 8 and 255) - (second shr 8 and 255)) +
                    kotlin.math.abs((first and 255) - (second and 255)) > 60
            } > 8
            if (changed) { previous = current; stableAt = SystemClock.uptimeMillis() }
            if (SystemClock.uptimeMillis() - stableAt >= quiet) break
            delay(100.milliseconds)
        } while (true)
        HiddenApps.command(owner, "display")
        return buildJsonObject { put("idle", true) }
    }

    private fun JsonObject.number(name: String) = get(name)?.jsonPrimitive?.intOrNull
        ?: throw DeviceFailure("adb_failed", "Android did not return display geometry")

    private fun JsonObject.coordinate(name: String): Float = (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull?.takeIf { it.isFinite() }
        ?: throw DeviceFailure("invalid_arguments", "Missing coordinate $name")

    private fun JsonObject.flag(name: String): Boolean {
        val value = get(name) ?: return false
        return (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: throw DeviceFailure("invalid_arguments", "$name must be a boolean")
    }

    private fun JsonObject.number(name: String, default: Int, minimum: Int, maximum: Int): Int {
        val value = get(name) ?: return default
        return (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in minimum..maximum }
            ?: throw DeviceFailure("invalid_arguments", "$name must be between $minimum and $maximum")
    }
}
