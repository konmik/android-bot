package com.zoffl.mybot.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.koin.android.ext.android.inject

class DeviceAccessibilityService : AccessibilityService(), DeviceBackend {
    private val screenshots: ScreenshotFrames by inject()
    private val gestureMutex = Mutex()
    @Volatile
    private var pendingGesture: CompletableDeferred<Boolean>? = null
    private data class CommandTarget(val displayId: Int)

    private class DisplayState {
        @Volatile var lastEventAt = SystemClock.uptimeMillis()
        @Volatile var lastScreenshotAt = 0L
    }

    private val targets = mutableMapOf<String, CommandTarget>()
    private val displayStates = ConcurrentHashMap<Int, DisplayState>()

    private fun target(owner: String): CommandTarget {
        HiddenApps.check(owner)
        return targets[owner] ?: CommandTarget(Display.DEFAULT_DISPLAY)
    }

    private fun displayState(owner: String): DisplayState =
        displayStates.getOrPut(target(owner).displayId) { DisplayState() }

    private suspend fun validateTarget(owner: String): CommandTarget {
        val expected = target(owner)
        if (HiddenApps.display(owner) != expected.displayId) {
            throw DeviceFailure("stale_display", "The target display changed; launch the app again")
        }
        HiddenApps.check(owner)
        return expected
    }

    private fun setTarget(owner: String, displayId: Int) {
        val next = CommandTarget(displayId)
        if (targets[owner] != next) {
            screenshots.forget(owner)
            targets[owner] = next
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        DeviceControl.attach(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        DeviceControl.detach(this)
        pendingGesture?.complete(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        DeviceControl.detach(this)
        pendingGesture?.complete(false)
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null && event.eventType and relevantEvents != 0) {
            val displayId = event.displayId
            if (displayId == Display.INVALID_DISPLAY) return
            val state = displayStates.getOrPut(displayId) { DisplayState() }
            state.lastEventAt = SystemClock.uptimeMillis()

        }
    }

    override suspend fun execute(owner: String, command: String, args: JsonObject): JsonElement =
        withContext(Dispatchers.IO) {
            if (command == "intent") {
                val result = if (DeviceControl.displayPolicy(owner) == DisplayPolicy.VirtualOnly || args.flag("hidden")) HiddenApps.launch(owner, args) else {
                    launchIntent(args).also { HiddenApps.clear(owner) }
                }
                screenshots.forget(owner)
                setTarget(owner, HiddenApps.display(owner))
                return@withContext result
            }
            if (listOf("ref", "text", "description", "resourceId", "until").any { args.containsKey(it) }) {
                throw DeviceFailure("disabled", "Accessibility selectors are disabled. Use the phone screenshot tool.")
            }
            setTarget(owner, HiddenApps.display(owner))
            when (command) {
                "type" -> {
                    val text = args.string("value")
                        ?: throw DeviceFailure("invalid_arguments", "type requires value")
                    val bundle = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    performFocused(owner, AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
                }
                "editor-action" -> {
                    if (args.containsKey("action")) throw DeviceFailure("invalid_arguments", "editor-action invokes the element's current IME action")
                    performFocused(owner, AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                "tap", "long-press", "swipe" -> {
                    gesture(owner, args, command == "swipe",
                        args.number("durationMs", when (command) { "long-press" -> 650; "swipe" -> 400; else -> 80 }, 1, 5000).toLong())
                    performed()
                }
                "press" -> press(owner, args)
                "screenshot" -> screenshot(owner)
                "wait" -> waitFor(owner, args)
                else -> throw DeviceFailure("unknown_command", "Unknown device command $command")
            }
        }

    override fun forget(owner: String) {
        screenshots.forget(owner)
    }

    private suspend fun performFocused(owner: String, action: Int, bundle: Bundle? = null): JsonObject {
        val displayId = validateTarget(owner).displayId
        val node = windowsOnAllDisplays[displayId].orEmpty().asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.isActive }
            .mapNotNull { it.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
            .firstOrNull { it.isEditable && it.isEnabled && it.actionList.any { supported -> supported.id == action } }
            ?: throw DeviceFailure("not_found", "Tap an editable input field before entering text")
        validateTarget(owner)
        if (!node.performAction(action, bundle)) {
            throw DeviceFailure("action_failed", "Android rejected the focused input action")
        }
        return performed()
    }

    private suspend fun screenshotPoint(owner: String, args: JsonObject, x: String, y: String): Pair<Float, Float> {
        val id = args.string("screenshotId")
        val displayId = validateTarget(owner).displayId
        val display = getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ?: throw DeviceFailure("display_unavailable", "The target display is no longer available")
        val bounds = screenBounds(owner)
        return screenshots.point(owner, id, displayId, display.rotation, bounds.width(), bounds.height(),
            args.coordinate(x), args.coordinate(y))
    }

    private suspend fun gesture(owner: String, args: JsonObject, swipe: Boolean, duration: Long) {
        gestureMutex.withLock {
            val (x1, y1) = screenshotPoint(owner, args, if (swipe) "x1" else "x", if (swipe) "y1" else "y")
            val (x2, y2) = if (swipe) screenshotPoint(owner, args, "x2", "y2") else x1 to y1
            val displayId = validateTarget(owner).displayId
            val completion = CompletableDeferred<Boolean>()
            pendingGesture = completion
            val path = Path().apply {
                moveTo(x1, y1)
                if (x1 != x2 || y1 != y2) lineTo(x2, y2)
            }
            val gesture = GestureDescription.Builder()
                .setDisplayId(displayId)
                .addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
            val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { completion.complete(true) }
                override fun onCancelled(gestureDescription: GestureDescription?) { completion.complete(false) }
            }, null)
            try {
                if (!accepted) throw DeviceFailure("gesture_failed", "Android rejected the gesture")
                val completed = try {
                    withContext(NonCancellable) { withTimeout(duration + 2000) { completion.await() } }
                } catch (_: TimeoutCancellationException) {
                    throw DeviceFailure("gesture_timeout", "Android did not report gesture completion")
                }
                currentCoroutineContext().ensureActive()
                if (!completed) throw DeviceFailure("gesture_cancelled", "Android cancelled the gesture")
            } finally { pendingGesture = null }
        }
    }

    private suspend fun press(owner: String, args: JsonObject): JsonObject {
        val key = args.string("action") ?: throw DeviceFailure("invalid_arguments", "press requires action")
        if (validateTarget(owner).displayId != Display.DEFAULT_DISPLAY) {
            if (key != "back") throw DeviceFailure("unsupported_action", "Only back is available on a hidden display")
            HiddenApps.back(owner)
            return performed()
        }
        val action = when (key) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick-settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> throw DeviceFailure("invalid_arguments", "Unsupported global action $key")
        }
        if (!performGlobalAction(action)) throw DeviceFailure("action_failed", "Android rejected the global action")
        return performed()
    }

    private fun launchIntent(args: JsonObject): JsonObject {
        val intent = args.string("uri")?.let { Intent.parseUri(it, Intent.URI_INTENT_SCHEME) } ?: Intent().apply {
            action = args.string("action") ?: Intent.ACTION_VIEW
            val data = args.string("data")?.let(Uri::parse)
            val type = args.string("type")
            if (type != null) setDataAndType(data, type) else this.data = data
            args.string("package")?.let(::setPackage)
            args.string("component")?.let { name ->
                component = ComponentName.unflattenFromString(name)
                    ?: throw DeviceFailure("invalid_arguments", "Invalid intent component")
            }
            args["categories"]?.let { categories ->
                (categories as? JsonArray ?: throw DeviceFailure("invalid_arguments", "categories must be an array"))
                    .forEach { category ->
                        addCategory((category as? JsonPrimitive)?.takeIf { it.isString }?.content
                            ?: throw DeviceFailure("invalid_arguments", "Each category must be a string"))
                    }
            }
            args["extras"]?.let { extras ->
                (extras as? JsonObject ?: throw DeviceFailure("invalid_arguments", "extras must be an object"))
                    .forEach { (key, value) ->
                        val primitive = value as? JsonPrimitive
                            ?: throw DeviceFailure("invalid_arguments", "Intent extras must be primitive values")
                        when {
                            primitive == JsonNull -> putExtra(key, null as String?)
                            primitive.isString -> putExtra(key, primitive.content)
                            primitive.booleanOrNull != null -> putExtra(key, primitive.booleanOrNull!!)
                            primitive.intOrNull != null -> putExtra(key, primitive.intOrNull!!)
                            primitive.longOrNull != null -> putExtra(key, primitive.longOrNull!!)
                            primitive.doubleOrNull != null -> putExtra(key, primitive.doubleOrNull!!)
                            else -> throw DeviceFailure("invalid_arguments", "Invalid intent extra $key")
                        }
                    }
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (failure: Exception) {
            throw DeviceFailure("intent_failed", failure.message ?: "Android could not launch the intent")
        }
        return performed()
    }

    private suspend fun waitFor(owner: String, args: JsonObject): JsonObject {
        if (!args.flag("idle")) throw DeviceFailure("disabled", "Only idle waits are available")
        val quiet = args.number("quietMs", 500, 50, 10000)
        val started = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - maxOf(displayState(owner).lastEventAt, started) < quiet) {
            validateTarget(owner)
            delay(50)
        }
        validateTarget(owner)
        return buildJsonObject { put("idle", true) }
    }

    private suspend fun screenshot(owner: String): JsonObject {
        val displayId = validateTarget(owner).displayId
        val display = getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ?: throw DeviceFailure("display_unavailable", "The target display is no longer available")
        val rotation = display.rotation
        val state = displayState(owner)
        delay((350 - (SystemClock.uptimeMillis() - state.lastScreenshotAt)).coerceAtLeast(0))
        validateTarget(owner)
        state.lastScreenshotAt = SystemClock.uptimeMillis()
        val screenshot = suspendCancellableCoroutine<ScreenshotResult> { continuation ->
            takeScreenshot(displayId, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    if (continuation.isActive) continuation.resume(screenshot) { _, result, _ -> result.hardwareBuffer.close() }
                    else screenshot.hardwareBuffer.close()
                }
                override fun onFailure(errorCode: Int) {
                    if (continuation.isActive) continuation.resumeWithException(
                        DeviceFailure("screenshot_failed", "Android screenshot capture failed with code $errorCode"))
                }
            })
        }
        try {
            return withContext(Dispatchers.IO) {
                val hardware = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                    ?: throw DeviceFailure("screenshot_failed", "Android returned an unreadable screenshot")
                val bitmap = try { hardware.copy(Bitmap.Config.ARGB_8888, false) } finally { hardware.recycle() }
                    ?: throw DeviceFailure("screenshot_failed", "Screenshot conversion failed")
                val (imageWidth, imageHeight) = ScreenshotGeometry.imageSize(bitmap.width, bitmap.height)
                var image = bitmap
                try {
                    image = Bitmap.createScaledBitmap(bitmap,
                        imageWidth, imageHeight, true)
                    val encoded = ByteArrayOutputStream().use { output ->
                        if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                            throw DeviceFailure("screenshot_failed", "Screenshot encoding failed")
                        }
                        output.toByteArray()
                    }
                    val directory = File(filesDir, "device-control/screenshots").apply { mkdirs() }
                    directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(7)?.forEach { it.delete() }
                    val file = File(directory, "${UUID.randomUUID()}.png")
                    file.writeBytes(encoded)
                    validateTarget(owner)
                    val bounds = screenBounds(owner)
                    if (display.rotation != rotation || bounds.width() != bitmap.width || bounds.height() != bitmap.height) {
                        file.delete()
                        throw DeviceFailure("stale_screenshot", "Display geometry changed during capture; capture again")
                    }
                    val frame = ScreenshotGeometry(file.nameWithoutExtension, displayId, rotation,
                        bitmap.width, bitmap.height, image.width, image.height)
                    currentCoroutineContext().ensureActive()
                    screenshots.save(owner, frame)
                    buildJsonObject {
                        put("screenshotId", frame.id)
                        put("displayId", displayId)
                        put("rotation", rotation)
                        put("path", "/device-control/screenshots/${file.name}")
                        put("width", image.width)
                        put("height", image.height)
                        put("screenWidth", bitmap.width)
                        put("screenHeight", bitmap.height)
                        put("scaleX", bitmap.width.toDouble() / image.width)
                        put("scaleY", bitmap.height.toDouble() / image.height)
                    }
                } finally {
                    if (image !== bitmap) image.recycle()
                    bitmap.recycle()
                }
            }
        } finally { screenshot.hardwareBuffer.close() }
    }

    private fun screenBounds(owner: String): Rect {
        val displayId = target(owner).displayId
        val display = getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ?: throw DeviceFailure("display_unavailable", "The target display is no longer available")
        return createDisplayContext(display).getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
    }

    private fun JsonObject.string(key: String): String? {
        val value = this[key] ?: return null
        return (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw DeviceFailure("invalid_arguments", "$key must be a string")
    }

    private fun JsonObject.flag(key: String): Boolean {
        val value = this[key] ?: return false
        return (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: throw DeviceFailure("invalid_arguments", "$key must be a boolean")
    }

    private fun JsonObject.number(key: String, default: Int, minimum: Int, maximum: Int): Int {
        val value = this[key] ?: return default
        val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        if (number == null || number !in minimum..maximum) {
            throw DeviceFailure("invalid_arguments", "$key must be between $minimum and $maximum")
        }
        return number
    }

    private fun JsonObject.coordinate(key: String): Float = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull
        ?.takeIf { it.isFinite() } ?: throw DeviceFailure("invalid_arguments", "$key must be a finite number")

    private fun performed(): JsonObject = buildJsonObject { put("performed", true) }

    private companion object {
        val relevantEvents = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED

    }
}
