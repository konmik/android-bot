package com.zoffl.mybot.device

import android.app.ActivityManager
import android.companion.CompanionDeviceManager
import android.content.AttributionSource
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.net.MacAddress
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.koin.core.module.dsl.singleOf
import org.json.JSONObject

object HiddenAppServer {
    private val dependencies = org.koin.dsl.koinApplication {
        modules(org.koin.dsl.module {
            singleOf(::createDisplayPool)
            factory { (cancelled: AtomicBoolean) -> ScreenUnlock(context, cancelled) }
        })
    }.koin
    private fun createDisplayPool() = HiddenDisplayPool<Target>()

    private lateinit var inputMethod: String
    private lateinit var inputProvider: Uri
    private const val ADDRESS = "02:00:00:00:4d:42"
    private val pool = dependencies.get<HiddenDisplayPool<Target>>()
    private val commands = Executors.newSingleThreadScheduledExecutor()
    private var idleRelease: ScheduledFuture<*>? = null
    private enum class DisplayPolicy { PhysicalAllowed, VirtualOnly }
    private val owners = ConcurrentHashMap<String, DisplayPolicy>()
    private val output = System.out
    private lateinit var context: Context
    private lateinit var taskManager: Any
    private lateinit var getTasks: Method
    private lateinit var taskArguments: Array<Any?>
    private lateinit var handler: Handler
    private var virtualDevice: Any? = null
    private lateinit var processLockFile: java.io.RandomAccessFile
    private lateinit var processLock: java.nio.channels.FileLock
    private val unlocks = ConcurrentHashMap<String, AtomicBoolean>()

    private class CommandFailure : Exception {
        val code: String

        constructor(code: String, error: Throwable) : super(error.toString(), error) {
            this.code = code
        }

        constructor(code: String, message: String) : super(message) {
            this.code = code
        }
    }

    private class Target(val display: VirtualDisplay, val reader: ImageReader) {
        val displayId = display.display.displayId
        var taskId = -1
        val taskIds = HashSet<Int>()
        var released = false
        @Volatile var takenOver = false
        @Volatile var frame: Bitmap? = null
        @Volatile var frameAt = 0L
        @Volatile var captureAfter = 0L
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) throw IllegalArgumentException("Missing app package.")
        inputMethod = ComponentName(args[0], "com.zoffl.mybot.device.AdbInputMethod").flattenToShortString()
        inputProvider = Uri.parse("content://" + args[0] + ".adb-input")
        val lockPath = "/data/local/tmp/mybot-device-control-" + android.os.Process.myUid() / 100000 + ".lock"
        processLockFile = java.io.RandomAccessFile(lockPath, "rw")
        android.system.Os.chmod(lockPath, 384)
        processLock = processLockFile.channel.lock()
        Looper.prepareMainLooper()
        handler = Handler(Looper.getMainLooper())
        val thread = Class.forName("android.app.ActivityThread")
        val activityThread = thread.getMethod("systemMain").invoke(null)
        val system = thread.getMethod("getSystemContext").invoke(activityThread) as Context
        val shellContext = system.createPackageContext("com.android.shell", 0)
        val attribution = shellContext.javaClass.getDeclaredField("mAttributionSource")
        attribution.isAccessible = true
        attribution.set(shellContext, AttributionSource.Builder(2000).setPackageName("com.android.shell").build())
        context = object : ContextWrapper(shellContext) {
            override fun getApplicationContext(): Context = this
            override fun getOpPackageName(): String = "com.android.shell"
            override fun getAttributionSource(): AttributionSource =
                AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
        }
        taskManager = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
        for (method in Class.forName("android.app.IActivityTaskManager").methods) {
            if (method.name != "getTasks") continue
            val types = method.parameterTypes
            if (types.isEmpty() || types[0] != Int::class.javaPrimitiveType) continue
            val values = arrayOfNulls<Any>(types.size)
            values[0] = 200
            var supported = true
            for (i in 1 until types.size) {
                if (types[i] == Boolean::class.javaPrimitiveType) values[i] = false
                else if (types[i] == Int::class.javaPrimitiveType) values[i] = -1
                else supported = false
            }
            if (supported) {
                getTasks = method
                taskArguments = values
                break
            }
        }
        if (!::getTasks.isInitialized) throw IllegalStateException("Android cannot report app task displays.")
        recoverInput()
        if (args.size > 1 && args[1] == "--recover") {
            System.exit(0)
            return
        }
        tasks()
        send(JSONObject().put("event", "ready"))
        Thread(::serve, "mybot-hidden-protocol").start()
        commands.scheduleWithFixedDelay({
            val target = pool.target ?: return@scheduleWithFixedDelay
            try {
                val current = tasks()
                if (moved(target, current)) takeover(target)
                else for (task in current) {
                    if (displayId(task) == target.displayId) target.taskIds.add(task.taskId)
                }
            } catch (error: Exception) {
                takeover(target)
            }
        }, 200, 200, TimeUnit.MILLISECONDS)
        Looper.loop()
    }

    private fun serve() {
        try {
            BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8)).use { input ->
                while (true) {
                    var line = readLine(input) ?: break
                    val request = JSONObject(line)
                    line = ""
                    val id = request.getString("id")
                    val operation = request.optString("operation")
                    if (operation == "cancel-unlock") {
                        unlocks[request.optString("attempt")]?.set(true)
                        continue
                    }
                    val unlocking = operation == "unlock-screen"
                    val cancelled = AtomicBoolean()
                    if (unlocking) unlocks[id] = cancelled
                    commands.submit {
                        var unlocker: ScreenUnlock? = null
                        try {
                            val result: JSONObject
                            if (unlocking) {
                                if (owners[request.optString("owner")] != DisplayPolicy.PhysicalAllowed) {
                                    throw CommandFailure("policy_denied", "Physical unlock is unavailable.")
                                }
                                unlocker = dependencies.get<ScreenUnlock> { org.koin.core.parameter.parametersOf(cancelled) }
                                val arguments = request.getJSONObject("args")
                                val secret = arguments.getString("secret").toCharArray()
                                arguments.remove("secret")
                                if (!unlocker.unlock(arguments.getString("kind"), secret)) {
                                    throw IllegalStateException("screen_unlock_failed")
                                }
                                result = JSONObject().put("unlocked", true)
                            } else result = executePreservingFocus(request)
                            send(JSONObject().put("id", id).put("ok", true).put("result", result))
                        } catch (error: Throwable) {
                            if (error !is Exception && error !is LinkageError) throw error
                            if (unlocking) {
                                send(JSONObject().put("id", id).put("ok", false).put("error", JSONObject()
                                    .put("code", "screen_unlock_failed").put("stage", unlocker?.stage() ?: "initialization")
                                    .put("message", "Screen unlock was not confirmed. Replace the screen credential in Settings.")))
                                return@submit
                            }
                            var cause = error
                            while (cause is InvocationTargetException && cause.cause != null) cause = cause.cause!!
                            val message = cause.message
                            val code = if (cause is CommandFailure) cause.code
                                else if (message != null && message.matches(Regex("[a-z_]+"))) message
                                else if (request.optString("operation") == "launch") "hidden_launch_failed" else "adb_failed"
                            send(JSONObject().put("id", id).put("ok", false).put("error", JSONObject()
                                .put("code", code).put("message", message ?: cause.toString())))
                        } finally {
                            if (unlocking) {
                                unlocks.remove(id)
                                request.remove("args")
                            }
                        }
                    }
                }
            }
        } catch (ignored: Exception) {
        } finally {
            for (cancelled in unlocks.values) cancelled.set(true)
            commands.shutdownNow()
            try {
                commands.awaitTermination(8, TimeUnit.SECONDS)
                recoverInput()
            } catch (ignored: Exception) {
            }
            destroyPool()
            virtualDevice?.let { device ->
                try { device.javaClass.getMethod("close").invoke(device) } catch (ignored: Exception) { }
                virtualDevice = null
            }
            System.exit(0)
        }
    }

    private fun readLine(input: BufferedReader): String? {
        val line = StringBuilder()
        var value: Int
        while (true) {
            value = input.read()
            if (value == -1 || value == '\n'.code) break
            if (line.length >= 1_048_576) throw IllegalArgumentException("Hidden request is too large.")
            if (value != '\r'.code) line.append(value.toChar())
        }
        return if (value == -1 && line.isEmpty()) null else line.toString()
    }

    private fun executePreservingFocus(request: JSONObject): JSONObject {
        val operation = request.optString("operation")
        if (operation != "launch" && operation != "type" && operation != "editor-action") return execute(request)
        val previous = focusedRoot()
        try {
            return execute(request)
        } catch (error: Exception) {
            val target = pool.owned(request.optString("owner"))
            if (target != null && error.message == "display_unavailable") guard(target)
            throw error
        } finally {
            val target = pool.owned(request.optString("owner"))
            if (previous != null && target != null) {
                val saved = Bundle()
                saved.putInt("focusTask", previous.javaClass.getField("taskId").getInt(previous))
                saved.putInt("controlledDisplay", target.displayId)
                saved.putInt("controlledTask", target.taskId)
                restoreFocus(saved)
            }
        }
    }

    private fun execute(request: JSONObject): JSONObject {
        val operation = request.getString("operation")
        val owner = request.optString("owner")
        val args = request.optJSONObject("args")
        if (operation == "ping") return JSONObject()
        if (owner.isEmpty() || owner.length > 128) throw IllegalArgumentException("Invalid hidden owner.")
        if (operation == "clear") {
            releaseOwner(owner)
            return JSONObject()
        }
        if (operation == "bind-owner") {
            val policy = DisplayPolicy.valueOf(args!!.getString("policy"))
            val existing = owners.putIfAbsent(owner, policy)
            if (existing != null && existing != policy) throw CommandFailure("policy_denied", "Owner policy cannot change.")
            return JSONObject()
        }
        val policy = owners[owner] ?: throw CommandFailure("invalid_owner", "Owner is not registered.")
        val strict = policy == DisplayPolicy.VirtualOnly
        if (strict && (operation == "visible-launch" || operation == "press" && args!!.optString("action") != "back")) {
            throw CommandFailure("policy_denied", "Only virtual app actions are available.")
        }
        val target = pool.owned(owner)
        if (operation == "launch") {
            pool.target?.let { if (moved(it, tasks())) takeover(it) }
            return launch(owner, args ?: JSONObject())
        }
        if (operation == "visible-launch") {
            try {
                val launch = intent(args!!).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val options = android.app.ActivityOptions.makeBasic()
                options.launchDisplayId = 0
                val result = Class.forName("android.app.IActivityTaskManager").getMethod("startActivityAsUser",
                    Class.forName("android.app.IApplicationThread"), String::class.java, String::class.java, Intent::class.java, String::class.java,
                    IBinder::class.java, String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Class.forName("android.app.ProfilerInfo"), Bundle::class.java, Int::class.javaPrimitiveType)
                    .invoke(taskManager, null, "com.android.shell", null, launch, launch.type, null, null, 0, 0, null, options.toBundle(), android.os.Process.myUid() / 100000) as Int
                if (result < 0) throw IllegalStateException("Android rejected the intent with result " + result)
            } catch (error: Exception) {
                var cause: Throwable = error
                while (cause is InvocationTargetException && cause.cause != null) cause = cause.cause!!
                throw CommandFailure("intent_failed", cause)
            }
            releaseOwner(owner)
            return JSONObject().put("performed", true)
        }
        if (strict && (target == null || target.displayId <= 0)) throw CommandFailure("hidden_target_required", "Launch an app on a virtual display first.")
        if (target != null) guard(target)
        val displayId = target?.displayId ?: 0
        if (operation == "display") return if (target == null) geometry(displayId) else describe(target)
        if (operation == "capture") return capture(target, displayId)
        val geometry = geometry(displayId)
        if (args != null && args.has("screenWidth") && (args.getInt("screenWidth") != geometry.getInt("screenWidth") || args.getInt("screenHeight") != geometry.getInt("screenHeight") || args.getInt("rotation") != geometry.getInt("rotation"))) throw IllegalStateException("stale_screenshot")
        if (operation == "tap" || operation == "long-press" || operation == "swipe") {
            val x = args!!.getDouble("x").toFloat()
            val y = args.getDouble("y").toFloat()
            val x2 = args.optDouble("x2", x.toDouble()).toFloat()
            val y2 = args.optDouble("y2", y.toDouble()).toFloat()
            for (value in floatArrayOf(x, y, x2, y2)) if (!value.isFinite()) throw IllegalArgumentException("invalid_arguments")
            if (x < 0 || y < 0 || x2 < 0 || y2 < 0 || x >= geometry.getInt("screenWidth") || x2 >= geometry.getInt("screenWidth") || y >= geometry.getInt("screenHeight") || y2 >= geometry.getInt("screenHeight")) throw IllegalArgumentException("invalid_arguments")
            if (target != null) guard(target)
            try {
                command("input", "-d", displayId.toString(), "swipe", x.toString(), y.toString(), x2.toString(), y2.toString(), args.getInt("durationMs").toString())
            } catch (error: Exception) {
                cancelGesture(displayId, x2, y2)
                throw error
            }
        } else if (operation == "press" || operation == "back") {
            val action = if (operation == "back") "back" else args!!.getString("action")
            if (displayId != 0 && action != "back") throw IllegalArgumentException("unsupported_action")
            if (action == "notifications" || action == "quick-settings") command("cmd", "statusbar", if (action == "notifications") "expand-notifications" else "expand-settings")
            else {
                val key = when (action) {
                    "back" -> "4"
                    "home" -> "3"
                    "recents" -> "187"
                    else -> throw IllegalArgumentException("invalid_arguments")
                }
                command("input", "-d", displayId.toString(), "keyevent", key)
            }
        } else if (operation == "type" || operation == "editor-action") input(target, displayId, operation, args!!)
        else throw IllegalArgumentException("Unknown ADB operation.")
        if (target != null && !(operation == "back" || operation == "press" && args!!.optString("action") == "back")) guard(target)
        return JSONObject().put("performed", true)
    }

    private fun cancelGesture(displayId: Int, x: Float, y: Float) {
        val now = android.os.SystemClock.uptimeMillis()
        val event = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_CANCEL, x, y, 0)
        try {
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            android.view.InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
            val type = Class.forName("android.hardware.input.InputManagerGlobal")
            type.getMethod("injectInputEvent", android.view.InputEvent::class.java, Int::class.javaPrimitiveType).invoke(type.getMethod("getInstance").invoke(null), event, 2)
        } catch (ignored: Exception) {
        } finally {
            event.recycle()
        }
    }

    private fun geometry(displayId: Int): JSONObject {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ?: throw IllegalStateException("display_unavailable")
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        return JSONObject().put("displayId", displayId).put("rotation", display.rotation).put("screenWidth", metrics.widthPixels).put("screenHeight", metrics.heightPixels)
    }

    private fun capture(target: Target?, displayId: Int): JSONObject {
        val result = geometry(displayId)
        val bitmap: Bitmap
        if (target == null) {
            val process = ProcessBuilder("screencap", "-p").start()
            try {
                val decoded = BitmapFactory.decodeStream(process.inputStream)
                if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0 || decoded == null) throw IllegalStateException("screenshot_failed")
                bitmap = decoded
            } finally {
                process.destroyForcibly()
            }
        } else {
            val deadline = android.os.SystemClock.uptimeMillis() + 3000
            while ((target.frame == null || target.frameAt < target.captureAfter) && android.os.SystemClock.uptimeMillis() < deadline) {
                guard(target)
                Thread.sleep(50)
            }
            synchronized(target) {
                if (target.frame == null || target.frameAt < target.captureAfter) throw IllegalStateException("screenshot_failed")
                bitmap = target.frame!!.copy(Bitmap.Config.ARGB_8888, false)!!
            }
        }
        try {
            if (bitmap.width != result.getInt("screenWidth") || bitmap.height != result.getInt("screenHeight")) throw IllegalStateException("stale_screenshot")
            val scale = minOf(1.0, 720.0 / minOf(bitmap.width, bitmap.height))
            val scaled = Bitmap.createScaledBitmap(bitmap, Math.round(bitmap.width * scale).toInt(), Math.round(bitmap.height * scale).toInt(), true)
            try {
                val png = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.PNG, 100, png)
                result.put("width", scaled.width).put("height", scaled.height).put("png", Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP))
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
            val after = geometry(displayId)
            if (after.getInt("rotation") != result.getInt("rotation") || after.getInt("screenWidth") != result.getInt("screenWidth") || after.getInt("screenHeight") != result.getInt("screenHeight")) throw IllegalStateException("stale_screenshot")
            if (target != null) guard(target)
            return result
        } finally {
            bitmap.recycle()
        }
    }

    private fun providerCall(uri: Uri, method: String, arg: String?, extras: Bundle): Bundle? {
        val authority = uri.authority
        val userId = android.os.Process.myUid() / 100000
        val token = android.os.Binder()
        val managerInterface = Class.forName("android.app.IActivityManager")
        val manager = ActivityManager::class.java.getMethod("getService").invoke(null)
        val holder = managerInterface.getMethod("getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType, IBinder::class.java, String::class.java)
            .invoke(manager, authority, userId, token, "mybot-input")
            ?: throw IllegalStateException("Input provider is unavailable.")
        try {
            val provider = holder.javaClass.getField("provider").get(holder)
            return Class.forName("android.content.IContentProvider").getMethod("call", AttributionSource::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java)
                .invoke(provider, AttributionSource.Builder(2000).setPackageName("com.android.shell").build(), authority, method, arg, extras) as Bundle?
        } finally {
            managerInterface.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.javaPrimitiveType)
                .invoke(manager, authority, token, userId)
        }
    }

    private fun input(target: Target?, displayId: Int, operation: String, args: JSONObject) {
        val deviceInput = target != null && android.os.Build.VERSION.SDK_INT >= 35
        val component = inputMethod
        val current = if (deviceInput) "" else command("settings", "get", "secure", "default_input_method").trim()
        var previous = current
        if (component == current && android.os.Build.VERSION.SDK_INT >= 35) {
            val saved = command("settings", "get", "secure", "default_device_input_method").trim()
            if (saved.isNotEmpty() && saved != "null") previous = saved
        }
        val enabled = if (deviceInput) "" else command("settings", "get", "secure", "enabled_input_methods").trim()
        val uri = inputProvider
        val recovery = Bundle()
        recovery.putString("previous", previous)
        recovery.putString("enabled", enabled)
        if (target != null) {
            val focused = focusedRoot() ?: throw IllegalStateException("focus_unavailable")
            recovery.putInt("focusTask", focused.javaClass.getField("taskId").getInt(focused))
            recovery.putInt("controlledDisplay", displayId)
            recovery.putInt("controlledTask", target.taskId)
        }
        providerCall(uri, "prepare", null, recovery)
        var focusedPackage: String? = null
        for (task in tasks()) {
            if (displayId(task) == displayId && task.topActivity != null) {
                focusedPackage = task.topActivity!!.packageName
                break
            }
        }
        if (focusedPackage == null) throw IllegalStateException("not_found")
        try {
            val request = Bundle()
            request.putInt("displayId", displayId)
            request.putString("package", focusedPackage)
            request.putString("operation", "session")
            var previousSession = -1L
            if (!deviceInput) {
                if (component != current) {
                    val before = providerCall(uri, "generation", null, Bundle())
                    previousSession = before?.getLong("generation", -1) ?: -1
                }
                command("ime", "enable", component)
                if (component != current) command("ime", "set", component)
            }
            if (target != null) {
                guard(target)
                Class.forName("android.app.IActivityTaskManager").getMethod("setFocusedTask", Int::class.javaPrimitiveType).invoke(taskManager, target.taskId)
                val focusDeadline = android.os.SystemClock.uptimeMillis() + 2000
                while (focusedDisplay() != displayId && android.os.SystemClock.uptimeMillis() < focusDeadline) {
                    guard(target)
                    Thread.sleep(50)
                }
                if (focusedDisplay() != displayId) throw IllegalStateException("focus_unavailable")
                val before = providerCall(uri, "input", null, request)
                if (before == null || before.containsKey("error") || before.getLong("session", -1) <= previousSession) {
                    renewInputFocus(target, focusedPackage)
                }
            }
            val deadline = android.os.SystemClock.uptimeMillis() + 3000
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                request.putString("operation", "session")
                request.remove("session")
                val session = providerCall(uri, "input", null, request)
                if (session != null && !session.containsKey("error") && session.getLong("session") > previousSession) {
                    request.putLong("session", session.getLong("session"))
                    request.putString("operation", operation)
                    request.putString("inputOwner", args.getString("inputOwner"))
                    request.putString("inputLease", args.getString("inputLease"))
                    if (args.has("value")) request.putString("value", args.getString("value"))
                    val result = providerCall(uri, "input", null, request)
                    if (result != null && !result.containsKey("error")) return
                    if (result == null || result.getString("error") != "stale_input") throw IllegalStateException(if (result == null) "action_failed" else result.getString("error"))
                }
                Thread.sleep(50)
            }
            throw CommandFailure("not_found", "Tap an editable input field before entering text")
        } finally {
            Thread.interrupted()
            try {
                if (!deviceInput) restoreInput(uri, previous, enabled)
            } finally {
                restoreFocus(recovery)
            }
            providerCall(uri, "clear", null, Bundle())
        }
    }

    private fun renewInputFocus(target: Target, packageName: String) {
        val wrapperClass = Class.forName("android.window.WindowInfosListenerForTest")
        val listenerClass = Class.forName("android.window.WindowInfosListener")
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
        val wrapper = wrapperClass.getConstructor().newInstance()
        val consumer = java.util.function.Consumer<Any> { }
        wrapperClass.getMethod("addWindowInfosListener", java.util.function.Consumer::class.java).invoke(wrapper, consumer)
        try {
            val listenersField = wrapperClass.getDeclaredField("mListeners")
            listenersField.isAccessible = true
            val listener = (listenersField.get(wrapper) as Map<*, *>).values.iterator().next()
            val deadline = android.os.SystemClock.uptimeMillis() + 2000
            var selected: Any? = null
            while (selected == null && android.os.SystemClock.uptimeMillis() < deadline) {
                guard(target)
                val state = listenerClass.getMethod("register").invoke(listener) as android.util.Pair<*, *>
                selected = inputWindow(state.first as Array<*>, target.displayId, packageName, uid)
                if (selected == null) Thread.sleep(50)
            }
            if (selected == null) throw IllegalStateException("focus_unavailable")
            val token = windowClass.getField("token").get(selected) as IBinder
            val name = windowClass.getField("name").get(selected) as String
            val transactionClass = Class.forName("android.view.SurfaceControl\$Transaction")
            guard(target)
            (transactionClass.getConstructor().newInstance() as AutoCloseable).use { transaction ->
                transactionClass.getMethod("removeCurrentInputFocus", Int::class.javaPrimitiveType).invoke(transaction, target.displayId)
                transactionClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(transaction, true)
            }
            guard(target)
            val state = listenerClass.getMethod("register").invoke(listener) as android.util.Pair<*, *>
            val current = inputWindow(state.first as Array<*>, target.displayId, packageName, uid)
            if (current == null || token != windowClass.getField("token").get(current)) throw IllegalStateException("focus_unavailable")
            (transactionClass.getConstructor().newInstance() as AutoCloseable).use { transaction ->
                transactionClass.getMethod("setFocusedWindow", IBinder::class.java, String::class.java, Int::class.javaPrimitiveType).invoke(transaction, token, name, target.displayId)
                transactionClass.getMethod("apply", Boolean::class.javaPrimitiveType).invoke(transaction, true)
            }
        } finally {
            wrapperClass.getMethod("removeWindowInfosListener", java.util.function.Consumer::class.java).invoke(wrapper, consumer)
        }
    }

    private fun inputWindow(windows: Array<*>, displayId: Int, packageName: String, uid: Int): Any? {
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val configClass = Class.forName("android.os.InputConfig")
        val excluded = configClass.getField("NOT_VISIBLE").getInt(null) or configClass.getField("NOT_FOCUSABLE").getInt(null)
        for (window in windows) {
            val type = windowClass.getField("layoutParamsType").getInt(window)
            if (windowClass.getField("displayId").getInt(window) == displayId &&
                windowClass.getField("inputConfig").getInt(window) and excluded == 0 &&
                (type >= android.view.WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW && type <= android.view.WindowManager.LayoutParams.LAST_APPLICATION_WINDOW ||
                    type >= android.view.WindowManager.LayoutParams.FIRST_SUB_WINDOW && type <= android.view.WindowManager.LayoutParams.LAST_SUB_WINDOW) &&
                windowClass.getField("token").get(window) != null) {
                if (windowClass.getField("ownerUid").getInt(window) != uid || packageName != windowClass.getField("packageName").get(window)) return null
                return window
            }
        }
        return null
    }

    private fun focusedRoot(): Any? =
        Class.forName("android.app.IActivityTaskManager").getMethod("getFocusedRootTaskInfo").invoke(taskManager)

    private fun focusedDisplay(): Int {
        val focused = focusedRoot() ?: return -1
        return focused.javaClass.getField("displayId").getInt(focused)
    }

    private fun restoreFocus(saved: Bundle) {
        val previous = saved.getInt("focusTask", -1)
        val controlledDisplay = saved.getInt("controlledDisplay", -1)
        if (previous < 0 || focusedDisplay() != controlledDisplay) return
        for (task in tasks()) {
            if (displayId(task) == controlledDisplay) {
                if (task.taskId == saved.getInt("controlledTask", -1)) Class.forName("android.app.IActivityTaskManager").getMethod("setFocusedRootTask", Int::class.javaPrimitiveType).invoke(taskManager, previous)
                return
            }
        }
    }

    private fun recoverInput() {
        val uri = inputProvider
        val saved = providerCall(uri, "recovery", null, Bundle()) ?: return
        if (saved.getString("previous", "")!!.isNotEmpty()) {
            if (inputMethod == command("settings", "get", "secure", "default_input_method").trim()) {
                restoreInput(uri, saved.getString("previous")!!, saved.getString("enabled", "")!!)
            } else {
                if (!saved.getString("enabled", "")!!.split(":").contains(inputMethod)) command("ime", "disable", inputMethod)
            }
        }
        restoreFocus(saved)
        providerCall(uri, "clear", null, Bundle())
    }

    private fun restoreInput(uri: Uri, previous: String, enabled: String) {
        if (previous.isNotEmpty() && previous != "null" && inputMethod == command("settings", "get", "secure", "default_input_method").trim()) command("ime", "set", previous)
        if (!enabled.split(":").contains(inputMethod)) command("ime", "disable", inputMethod)
    }

    private fun launch(owner: String, args: JSONObject): JSONObject {
        try {
            val intent = intent(args)
            val resolved = intent.resolveActivity(context.packageManager) ?: throw IllegalArgumentException("No app can open the hidden intent.")
            val continuing = pool.owned(owner) != null
            val target = pool.acquire(owner, ::createDisplay)
            cancelIdleRelease()
            clearFrame(target)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or if (continuing) 0 else Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            command("am", "start", "-W", "--display", target.displayId.toString(), intent.toUri(Intent.URI_INTENT_SCHEME))
            val deadline = android.os.SystemClock.uptimeMillis() + 5000
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                for (task in tasks()) {
                    if (displayId(task) != target.displayId) continue
                    target.taskIds.add(task.taskId)
                    if (task.topActivity != null && task.topActivity!!.packageName == resolved.packageName) {
                        target.taskId = task.taskId
                        return describe(target).put("hidden", true)
                    }
                }
                Thread.sleep(50)
            }
            throw IllegalStateException("Android did not start the app on the hidden display.")
        } catch (error: Exception) {
            releaseOwner(owner)
            throw error
        }
    }

    private fun clearFrame(target: Target) {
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

    private fun releaseOwner(owner: String) {
        if (!pool.release(owner, android.os.SystemClock.elapsedRealtime())) return
        clearFrame(pool.target!!)
        cancelIdleRelease()
        scheduleIdleRelease(pool.generation)
    }

    private fun scheduleIdleRelease(generation: Long) {
        val delay = maxOf(0L, pool.idleDeadline - android.os.SystemClock.elapsedRealtime())
        idleRelease = commands.schedule({
            val expired = pool.expire(generation, android.os.SystemClock.elapsedRealtime())
            if (expired != null) {
                idleRelease = null
                release(expired)
            } else if (pool.generation == generation && pool.owner == null && pool.target != null) scheduleIdleRelease(generation)
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun destroyPool() {
        cancelIdleRelease()
        pool.destroy()?.let(::release)
    }

    private fun takeover(target: Target) {
        target.takenOver = true
        val owner = pool.owner
        if (owner != null) {
            try { send(JSONObject().put("event", "takeover").put("owner", owner)) } catch (ignored: Exception) { }
        }
        destroyPool()
    }

    private fun intent(args: JSONObject): Intent {
        if (args.has("uri")) return Intent.parseUri(args.getString("uri"), Intent.URI_INTENT_SCHEME)
        val packageName = args.optString("package", null)
        if (packageName != null && !args.has("action") && !args.has("data") && !args.has("component")) {
            val launcher = context.packageManager.getLaunchIntentForPackage(packageName) ?: throw IllegalArgumentException("The app has no launcher activity.")
            addExtras(launcher, args.optJSONObject("extras"))
            return launcher
        }
        val intent = Intent(args.optString("action", Intent.ACTION_VIEW))
        val data = if (args.has("data")) Uri.parse(args.getString("data")) else null
        if (args.has("type")) intent.setDataAndType(data, args.getString("type"))
        else intent.data = data
        if (packageName != null) intent.setPackage(packageName)
        if (args.has("component")) {
            val component = ComponentName.unflattenFromString(args.getString("component")) ?: throw IllegalArgumentException("Invalid intent component.")
            intent.component = component
        }
        val categories = args.optJSONArray("categories")
        if (args.has("categories") && categories == null) throw IllegalArgumentException("categories must be an array.")
        if (categories != null) for (i in 0 until categories.length()) intent.addCategory(categories.getString(i))
        if (args.has("extras") && args.optJSONObject("extras") == null) throw IllegalArgumentException("extras must be an object.")
        addExtras(intent, args.optJSONObject("extras"))
        return intent
    }

    private fun addExtras(intent: Intent, extras: JSONObject?) {
        if (extras == null) return
        val keys = extras.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = extras.get(key)
            when {
                value == JSONObject.NULL -> intent.putExtra(key, null as String?)
                value is String -> intent.putExtra(key, value)
                value is Boolean -> intent.putExtra(key, value)
                value is Int -> intent.putExtra(key, value)
                value is Long -> intent.putExtra(key, value)
                value is Number -> intent.putExtra(key, value.toDouble())
                else -> throw IllegalArgumentException("Intent extras must be primitive values.")
            }
        }
    }

    private fun createDisplay(): Target {
        if (virtualDevice == null) {
            val association = association()
            val managerClass = Class.forName("android.companion.virtual.VirtualDeviceManager")
            val serviceClass = Class.forName("android.companion.virtual.IVirtualDeviceManager")
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "virtualdevice") as IBinder?
                ?: throw IllegalStateException("Hidden apps require Android virtual device support.")
            val service = Class.forName("android.companion.virtual.IVirtualDeviceManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            val manager = managerClass.getConstructor(serviceClass, Context::class.java).newInstance(service, context)
            val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
            val builderClass = Class.forName("android.companion.virtual.VirtualDeviceParams\$Builder")
            val builder = builderClass.getConstructor().newInstance()
            builderClass.getMethod("setLockState", Int::class.javaPrimitiveType).invoke(builder, 1)
            if (android.os.Build.VERSION.SDK_INT >= 35) builderClass.getMethod("setInputMethodComponent", ComponentName::class.java)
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
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, android.view.Surface::class.java, Int::class.javaPrimitiveType,
                java.util.concurrent.Executor::class.java, VirtualDisplay.Callback::class.java).invoke(device,
                width, height, metrics.densityDpi, reader.surface, flags, null, null) as VirtualDisplay
            val windowBinder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "window") as IBinder?
            val windows = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, windowBinder)
            Class.forName("android.view.IWindowManager").getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(windows, display.display.displayId, 0)
            val target = Target(display, reader)
            reader.setOnImageAvailableListener({ source ->
                synchronized(target) {
                    if (target.released) return@setOnImageAvailableListener
                    val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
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
                    } finally {
                        image.close()
                    }
                }
            }, handler)
            return target
        } catch (error: Exception) {
            try { display?.release() } finally { reader.close() }
            throw error
        }
    }

    private fun release(target: Target) {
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

    private fun association(): Int {
        val user = android.os.Process.myUid() / 100000
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
        val existing = ownAssociation(manager)
        if (existing >= 0) return existing
        command("cmd", "companiondevice", "associate", user.toString(), "com.android.shell", ADDRESS,
            "android.app.role.COMPANION_DEVICE_APP_STREAMING", "true")
        val created = ownAssociation(manager)
        if (created < 0) throw IllegalStateException("Android could not authorize the hidden virtual device.")
        return created
    }

    private fun ownAssociation(manager: CompanionDeviceManager): Int {
        val address = MacAddress.fromString(ADDRESS)
        for (association in manager.myAssociations) {
            if (address == association.deviceMacAddress) return association.id
        }
        return -1
    }

    private fun command(vararg args: String): String {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        try {
            if (!process.waitFor(if (args.isNotEmpty() && args[0] == "input") 7 else 5, TimeUnit.SECONDS)) throw IllegalStateException("ADB command timed out.")
        } catch (error: Exception) {
            process.destroyForcibly()
            throw error
        }
        val result = StringBuilder()
        BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (result.length >= 65536) break
                result.append(line).append('\n')
            }
        }
        if (process.exitValue() != 0) throw IllegalStateException(result.toString())
        return result.toString()
    }

    private fun tasks(): List<ActivityManager.RunningTaskInfo> {
        val result = ArrayList<ActivityManager.RunningTaskInfo>()
        for (task in getTasks.invoke(taskManager, *taskArguments) as List<*>) {
            result.add(task as ActivityManager.RunningTaskInfo)
        }
        return result
    }

    private fun displayId(task: ActivityManager.RunningTaskInfo): Int = task.javaClass.getField("displayId").getInt(task)

    private fun moved(target: Target, tasks: List<ActivityManager.RunningTaskInfo>): Boolean {
        for (task in tasks) {
            if (target.taskIds.contains(task.taskId) && displayId(task) != target.displayId) return true
        }
        return false
    }

    private fun guard(target: Target) {
        val current = tasks()
        if (target.takenOver || moved(target, current)) {
            takeover(target)
            throw IllegalStateException("user_takeover")
        }
        for (task in current) if (displayId(task) == target.displayId) return
        throw IllegalStateException("hidden_target_required")
    }

    private fun describe(target: Target): JSONObject = geometry(target.displayId).put("taskId", target.taskId)

    private fun send(message: JSONObject) {
        synchronized(output) {
            output.println(message)
            output.flush()
        }
    }
}
