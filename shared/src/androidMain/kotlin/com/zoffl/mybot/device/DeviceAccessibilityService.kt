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
import kotlin.math.roundToInt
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
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class DeviceAccessibilityService : AccessibilityService(), DeviceBackend {
    private data class Element(
        val key: String,
        val node: AccessibilityNodeInfo,
        val json: JsonObject,
        val bounds: Rect,
    )

    private data class Screen(
        val revision: Long,
        val app: String?,
        val windows: JsonArray,
        val elements: List<Element>,
        val truncated: Boolean,
    )

    private data class Observation(
        val id: String,
        val elements: Map<String, JsonObject>,
    )

    private data class Reference(val revision: Long, val key: String, val identity: JsonObject)

    private val histories = linkedMapOf<String, LinkedHashMap<String, Observation>>()
    private val references = linkedMapOf<String, Map<String, Reference>>()
    private val gestureMutex = Mutex()
    @Volatile
    private var pendingGesture: CompletableDeferred<Boolean>? = null
    private data class CommandTarget(val displayId: Int)

    private class DisplayState {
        @Volatile var revision = 0L
        @Volatile var lastEventAt = SystemClock.uptimeMillis()
        @Volatile var scrollPosition: List<Int>? = null
    }

    private val targets = mutableMapOf<String, CommandTarget>()
    private val displayStates = ConcurrentHashMap<Int, DisplayState>()
    private var snapshotNumber = 0L
    private var referenceNumber = 0L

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
            references.remove(owner)
            histories.remove(owner)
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
            state.revision++
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
                state.scrollPosition = listOf(event.windowId, event.scrollX, event.scrollY, event.fromIndex, event.toIndex)
            }
        }
    }

    override suspend fun execute(owner: String, command: String, args: JsonObject): JsonElement =
        withContext(Dispatchers.IO) {
            if (command == "intent") {
                val result = if (args.flag("hidden")) HiddenApps.launch(owner, args) else {
                    launchIntent(args).also { HiddenApps.clear(owner) }
                }
                references.remove(owner)
                histories.remove(owner)
                setTarget(owner, HiddenApps.display(owner))
                return@withContext result
            }
            setTarget(owner, HiddenApps.display(owner))
            when (command) {
                "screen" -> observe(owner, args)
                "find" -> find(owner, args)
                "click" -> perform(owner, args, AccessibilityNodeInfo.ACTION_CLICK)
                "long-click" -> perform(owner, args, AccessibilityNodeInfo.ACTION_LONG_CLICK)
                "type" -> {
                    val text = args.string("value")
                        ?: throw DeviceFailure("invalid_arguments", "type requires value")
                    val bundle = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    perform(owner, args, AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
                }
                "editor-action" -> {
                    if (args.containsKey("action")) throw DeviceFailure("invalid_arguments", "editor-action invokes the element's current IME action")
                    perform(owner, args, AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                "tap", "long-press" -> {
                    val point = targetPoint(owner, args)
                    gesture(owner, point.first, point.second, point.first, point.second,
                        args.number("durationMs", if (command == "long-press") 650 else 80, 1, 5000).toLong())
                    performed()
                }
                "swipe" -> {
                    gesture(owner, args.coordinate("x1"), args.coordinate("y1"), args.coordinate("x2"),
                        args.coordinate("y2"), args.number("durationMs", 400, 1, 5000).toLong())
                    performed()
                }
                "scroll" -> scroll(owner, args)
                "press" -> press(owner, args)
                "screenshot" -> screenshot(owner)
                "wait" -> waitFor(owner, args)
                else -> throw DeviceFailure("unknown_command", "Unknown device command $command")
            }
        }

    private fun collect(owner: String): Screen {
        val displayId = target(owner).displayId
        val collectedRevision = displayState(owner).revision
        val collected = mutableListOf<Element>()
        val windowData = mutableListOf<JsonElement>()
        var count = 0
        var truncated = false
        var app: String? = null
        var textBudget = 262144
        fun bounded(value: String, limit: Int = 1000): String {
            val count = minOf(value.length, limit, textBudget)
            if (count < value.length) truncated = true
            textBudget -= count
            return value.take(count)
        }
        fun visit(node: AccessibilityNodeInfo, window: Int, path: String, depth: Int, passwordParent: Boolean) {
            if (count >= 2000 || depth > 64) {
                truncated = true
                return
            }
            count++
            val password = passwordParent || node.isPassword
            val bounds = Rect().also(node::getBoundsInScreen)
            val text = if (password) null else node.text?.toString()?.takeIf { it.isNotBlank() }
            val description = if (password) null else node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            val stateDescription = if (password) null else node.stateDescription?.toString()?.takeIf { it.isNotBlank() }
            val actions = node.actionList.mapNotNull { actionNames[it.id] }.distinct()
            if (node.isVisibleToUser && (text != null || description != null || stateDescription != null || actions.isNotEmpty() ||
                        node.isEditable || node.isScrollable || node.isCheckable || node.isPassword)) {
                val data = buildJsonObject {
                    put("window", window)
                    put("role", role(node).take(100))
                    val clipped = mutableListOf<JsonElement>()
                    for ((key, value) in listOf("text" to text, "description" to description,
                        "resourceId" to node.viewIdResourceName, "stateDescription" to stateDescription)) {
                        if (value != null) {
                            val output = bounded(value, if (key == "resourceId") 500 else 1000)
                            put(key, output)
                            if (output != value) clipped.add(JsonPrimitive(key))
                        }
                    }
                    if (clipped.isNotEmpty()) put("clipped", JsonArray(clipped))
                    val state = buildJsonArray {
                        if (!node.isEnabled) add(JsonPrimitive("disabled"))
                        if (node.isFocused) add(JsonPrimitive("focused"))
                        if (node.isSelected) add(JsonPrimitive("selected"))
                        if (node.isCheckable) add(JsonPrimitive(if (node.isChecked) "checked" else "unchecked"))
                        if (password) add(JsonPrimitive("password"))
                    }
                    if (state.isNotEmpty()) put("state", state)
                    if (actions.isNotEmpty()) put("actions", JsonArray(actions.map(::JsonPrimitive)))
                    put("bounds", bounds.json())
                }
                collected.add(Element("$window/$path", node, data, bounds))
            }
            for (index in 0 until node.childCount) {
                if (count >= 2000) {
                    truncated = true
                    break
                }
                node.getChild(index)?.let { visit(it, window, "$path/$index", depth + 1, password) }
            }
        }
        val availableWindows = windowsOnAllDisplays[displayId].orEmpty()
        if (availableWindows.size > 64) truncated = true
        val windows = availableWindows.take(64)
        for (window in windows) {
            windowData.add(buildJsonObject {
                put("id", window.id)
                put("type", when (window.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
                    AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
                    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "accessibility-overlay"
                    else -> "other"
                })
                put("focused", window.isFocused)
                put("active", window.isActive)
                window.title?.toString()?.takeIf { it.isNotBlank() }?.let { put("title", it.take(500)) }
            })
            val root = window.root ?: continue
            if (window.isActive || app == null) app = root.packageName?.toString()
            visit(root, window.id, "0", 0, false)
        }
        if (windows.isEmpty() && displayId == Display.DEFAULT_DISPLAY) rootInActiveWindow?.let { root ->
            app = root.packageName?.toString()
            visit(root, root.windowId, "0", 0, false)
        }
        return Screen(collectedRevision, app, JsonArray(windowData), collected, truncated)
    }

    private fun observe(owner: String, args: JsonObject, screen: Screen = collect(owner)): JsonObject {
        val includeBounds = args.flag("includeBounds")
        val snapshot = (++snapshotNumber).toString()
        val refs = linkedMapOf<String, Reference>()
        val elements = linkedMapOf<String, JsonObject>()
        val previousRefs = references[owner].orEmpty().entries.associate { it.value.key to it }
        screen.elements.forEach { element ->
            val ref = previousRefs[element.key]?.takeIf { it.value.identity == element.json }?.key
                ?: "e${++referenceNumber}"
            refs[ref] = Reference(screen.revision, element.key, element.json)
            elements[element.key] = JsonObject(buildMap {
                put("ref", JsonPrimitive(ref))
                putAll(element.json.filterKeys { includeBounds || it != "bounds" })
            })
        }
        references[owner] = refs
        val history = histories.getOrPut(owner) { linkedMapOf() }
        val since = args.string("since")?.let { id ->
            history[id] ?: throw DeviceFailure("stale_snapshot", "The previous snapshot is unavailable; request a full screen")
        }
        history[snapshot] = Observation(snapshot, elements)
        while (history.size > 8) history.remove(history.keys.first())
        while (histories.size > 8) {
            val removed = histories.keys.first()
            histories.remove(removed)
            references.remove(removed)
        }
        return buildJsonObject {
            put("snapshot", snapshot)
            screen.app?.let { put("app", it) }
            put("windows", screen.windows)
            put("truncated", screen.truncated)
            if (since == null) {
                put("elements", JsonArray(elements.values.toList()))
            } else {
                val previous = since.elements.values.associateBy { it.getValue("ref") }
                val current = elements.values.associateBy { it.getValue("ref") }
                put("since", since.id)
                put("added", JsonArray(current.filterKeys { it !in previous }.values.toList()))
                put("changed", JsonArray(current.filter { (ref, value) ->
                    ref in previous && value != previous[ref]
                }.values.toList()))
                put("removed", JsonArray(previous.keys.filter { it !in current }))
            }
        }
    }

    private fun find(owner: String, args: JsonObject): JsonObject {
        requireSelector(args)
        val screen = collect(owner)
        val matches = matches(owner, args, screen)
        val observation = observe(owner, args, screen)
        val keys = matches.map { it.key }.toSet()
        val refreshedRefs = references.getValue(owner).entries.associate { it.value.key to it.key }
        val all = screen.elements.mapNotNull { element ->
            if (element.key !in keys) null else elementOutput(element, refreshedRefs.getValue(element.key), args.flag("includeBounds"))
        }
        return buildJsonObject {
            put("snapshot", observation.getValue("snapshot"))
            put("matches", JsonArray(all))
            put("truncated", screen.truncated)
        }
    }

    private fun matches(owner: String, selector: JsonObject, screen: Screen): List<Element> {
        selector.string("ref")?.let { ref ->
            val saved = references[owner]?.get(ref)
                ?: throw DeviceFailure("stale_reference", "Element reference is unavailable; request a fresh screen")
            if (saved.revision != screen.revision) {
                throw DeviceFailure("stale_reference", "The screen changed; request a fresh screen")
            }
            val match = screen.elements.firstOrNull { it.key == saved.key && it.json == saved.identity }
                ?: throw DeviceFailure("stale_reference", "The element changed; request a fresh screen")
            return listOf(match).filter { matchesText(it, selector) }
        }
        return screen.elements.filter { matchesText(it, selector) }
    }

    private fun matchesText(element: Element, selector: JsonObject): Boolean =
        listOf("text", "description", "resourceId").all { key ->
            selector.string(key)?.let { expected ->
                val actual = when (key) {
                    "text" -> if (element.json.containsKey("text")) element.node.text?.toString() else null
                    "description" -> if (element.json.containsKey("description")) element.node.contentDescription?.toString() else null
                    else -> element.node.viewIdResourceName
                }
                actual == expected
            } ?: true
        }

    private fun select(owner: String, args: JsonObject, screen: Screen = collect(owner)): Element {
        requireSelector(args)
        val matches = matches(owner, args, screen)
        if (matches.isEmpty()) throw DeviceFailure("not_found", "No accessible element matches the selector")
        if (matches.size > 1) {
            val observation = observe(owner, args, screen)
            val matchKeys = matches.map { it.key }.toSet()
            val refreshedRefs = references.getValue(owner).entries.associate { it.value.key to it.key }
            val details = buildJsonObject {
                put("snapshot", observation.getValue("snapshot"))
                put("matches", JsonArray(screen.elements.mapNotNull { element ->
                    if (element.key in matchKeys) elementOutput(element, refreshedRefs.getValue(element.key), false) else null
                }))
            }
            throw DeviceFailure("ambiguous", "Several elements match; select a reference from matches", details)
        }
        return matches.single()
    }

    private suspend fun perform(owner: String, args: JsonObject, action: Int, bundle: Bundle? = null): JsonObject {
        var node: AccessibilityNodeInfo? = select(owner, args).node
        repeat(65) {
            val candidate = node ?: throw DeviceFailure("unsupported_action", "This element does not support the requested action")
            if (candidate.isEnabled && candidate.actionList.any { it.id == action }) {
                validateTarget(owner)
                if (!candidate.performAction(action, bundle)) {
                    throw DeviceFailure("action_failed", "Android rejected the accessibility action")
                }
                return performed()
            }
            node = candidate.parent
        }
        throw DeviceFailure("unsupported_action", "No actionable parent was found")
    }

    private fun targetPoint(owner: String, args: JsonObject): Pair<Float, Float> {
        if (args.containsKey("x") || args.containsKey("y")) return args.coordinate("x") to args.coordinate("y")
        val bounds = select(owner, args).bounds
        if (bounds.isEmpty) throw DeviceFailure("invalid_target", "The element has empty screen bounds")
        return bounds.exactCenterX() to bounds.exactCenterY()
    }

    private suspend fun gesture(owner: String, x1: Float, y1: Float, x2: Float, y2: Float, duration: Long) {
        val screenBounds = screenBounds(owner)
        for ((x, y) in listOf(x1 to y1, x2 to y2)) {
            if (!x.isFinite() || !y.isFinite() || x < 0 || y < 0 || x >= screenBounds.width() || y >= screenBounds.height()) {
                throw DeviceFailure("invalid_arguments", "Gesture coordinates are outside the target display")
            }
        }
        gestureMutex.withLock {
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

    private suspend fun scroll(owner: String, args: JsonObject): JsonObject {
        val direction = args.string("direction") ?: "down"
        val action = when (direction) {
            "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
            "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
            "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
            "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
            else -> throw DeviceFailure("invalid_arguments", "direction must be down, up, left, or right")
        }
        val until = args["until"]?.let { it as? JsonObject
            ?: throw DeviceFailure("invalid_arguments", "until must be an element selector") }
        until?.let(::requireSelector)
        val max = args.number("maxScrolls", if (args.flag("bottom") || until != null) 50 else 1, 1, 200)
        var scrolls = 0
        var reason = "limit"
        var screen = collect(owner)
        val initialTarget = if (hasSelector(args)) select(owner, args, screen) else null
        while (scrolls < max) {
            currentCoroutineContext().ensureActive()
            validateTarget(owner)
            if (until != null && matches(owner, until, screen).isNotEmpty()) {
                reason = "target"
                break
            }
            val target = initialTarget?.let { initial ->
                screen.elements.firstOrNull {
                    it.key == initial.key && it.json["role"] == initial.json["role"] &&
                        it.json["resourceId"] == initial.json["resourceId"]
                } ?: throw DeviceFailure("stale_reference", "The scroll container changed; request a fresh screen")
            }
            var node = target?.node ?: screen.elements.firstOrNull { it.node.isScrollable }?.node
            var handled = false
            var canScroll = false
            val previousPosition = displayState(owner).scrollPosition
            repeat(65) {
                val candidate = node
                if (!handled && candidate != null) {
                    val supported = when {
                        candidate.actionList.any { it.id == action } -> action
                        direction in listOf("down", "right") && candidate.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD } -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        direction in listOf("up", "left") && candidate.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD } -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                        else -> null
                    }
                    if (supported != null) {
                        validateTarget(owner)
                        handled = true
                        canScroll = candidate.performAction(supported)
                    } else node = candidate.parent
                }
            }
            if (handled && !canScroll) {
                reason = "end"
                break
            }
            if (!handled) {
                val bounds = (target?.bounds ?: screenBounds(owner)).let { Rect(it) }
                if (!bounds.intersect(screenBounds(owner)) || bounds.width() < 20 || bounds.height() < 20) {
                    throw DeviceFailure("invalid_target", "The scroll area has no usable screen bounds")
                }
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                val left = bounds.left + bounds.width() * 0.2f
                val right = bounds.left + bounds.width() * 0.8f
                val top = bounds.top + bounds.height() * 0.2f
                val bottom = bounds.top + bounds.height() * 0.8f
                when (direction) {
                    "down" -> gesture(owner, cx, bottom, cx, top, 400)
                    "up" -> gesture(owner, cx, top, cx, bottom, 400)
                    "left" -> gesture(owner, left, cy, right, cy, 400)
                    "right" -> gesture(owner, right, cy, left, cy, 400)
                }
            }
            scrolls++
            val started = SystemClock.uptimeMillis()
            do {
                delay(50)
                validateTarget(owner)
                val now = SystemClock.uptimeMillis()
            } while (now - started < 200 || (now - displayState(owner).lastEventAt < 150 && now - started < 1200))
            val next = collect(owner)
            if (screen.elements.map { it.json } == next.elements.map { it.json } && displayState(owner).scrollPosition == previousPosition) {
                reason = "unchanged"
                screen = next
                break
            }
            screen = next
        }
        if (until != null && matches(owner, until, screen).isNotEmpty()) reason = "target"
        return buildJsonObject {
            put("scrolls", scrolls)
            put("reason", reason)
            put("screen", observe(owner, args, screen))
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
        if (args.flag("idle")) {
            val quiet = args.number("quietMs", 500, 50, 10000)
            val started = SystemClock.uptimeMillis()
            while (SystemClock.uptimeMillis() - maxOf(displayState(owner).lastEventAt, started) < quiet) {
                validateTarget(owner)
                delay(50)
            }
            return observe(owner, args)
        }
        requireSelector(args)
        while (true) {
            validateTarget(owner)
            val screen = collect(owner)
            if (matches(owner, args, screen).isNotEmpty()) return find(owner, args)
            delay(100)
        }
    }

    private suspend fun screenshot(owner: String): JsonObject {
        val displayId = validateTarget(owner).displayId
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
                val scale = minOf(1.0, 2000.0 / bitmap.width, 2000.0 / bitmap.height)
                var image = bitmap
                try {
                    image = Bitmap.createScaledBitmap(bitmap,
                        (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                        (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
                    var encoded: ByteArray
                    while (true) {
                        encoded = ByteArrayOutputStream().use { output ->
                            if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                                throw DeviceFailure("screenshot_failed", "Screenshot encoding failed")
                            }
                            output.toByteArray()
                        }
                        if (encoded.size <= 3 * 1024 * 1024) break
                        val smaller = Bitmap.createScaledBitmap(image,
                            (image.width * 0.75).toInt().coerceAtLeast(1),
                            (image.height * 0.75).toInt().coerceAtLeast(1), true)
                        if (image !== bitmap) image.recycle()
                        image = smaller
                    }
                    val directory = File(filesDir, "device-control/screenshots").apply { mkdirs() }
                    directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(7)?.forEach { it.delete() }
                    val file = File(directory, "${UUID.randomUUID()}.png")
                    file.writeBytes(encoded)
                    buildJsonObject {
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

    private fun role(node: AccessibilityNodeInfo): String {
        val name = node.className?.toString()?.substringAfterLast('.') ?: "element"
        return when {
            node.isEditable -> "textbox"
            name.contains("Button", true) -> "button"
            node.isCheckable -> "checkbox"
            name.contains("Image", true) -> "image"
            node.isScrollable -> "scroll-area"
            name.contains("Text", true) -> "text"
            else -> name
        }
    }

    private fun elementOutput(element: Element, ref: String, bounds: Boolean): JsonObject = JsonObject(buildMap {
        put("ref", JsonPrimitive(ref))
        putAll(element.json.filterKeys { bounds || it != "bounds" })
    })

    private fun hasSelector(args: JsonObject): Boolean = listOf("ref", "text", "description", "resourceId").any { args.containsKey(it) }

    private fun requireSelector(args: JsonObject) {
        if (!hasSelector(args)) throw DeviceFailure("invalid_arguments", "An element selector is required")
        for (key in listOf("ref", "text", "description", "resourceId")) {
            if (args.containsKey(key) && args.string(key).isNullOrEmpty()) {
                throw DeviceFailure("invalid_arguments", "$key must be a nonempty string")
            }
        }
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

    private fun Rect.json(): JsonArray = JsonArray(listOf(left, top, right, bottom).map(::JsonPrimitive))

    private fun performed(): JsonObject = buildJsonObject { put("performed", true) }

    private companion object {
        val relevantEvents = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED

        val actionNames = mapOf(
            AccessibilityNodeInfo.ACTION_CLICK to "click",
            AccessibilityNodeInfo.ACTION_LONG_CLICK to "long-click",
            AccessibilityNodeInfo.ACTION_SET_TEXT to "type",
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD to "scroll-forward",
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD to "scroll-backward",
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id to "scroll-up",
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id to "scroll-down",
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id to "scroll-left",
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id to "scroll-right",
            AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id to "editor-action",
        )
    }
}
