package com.zoffl.mybot.device

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

@SuppressLint("PrivateApi", "StaticFieldLeak")
object HiddenAppServer {
    private val dependencies = org.koin.dsl.koinApplication {
        modules(org.koin.dsl.module {
            factory { (cancelled: AtomicBoolean) -> ScreenUnlock(context, cancelled) }
        })
    }.koin

    private val commands = Executors.newSingleThreadScheduledExecutor()
    private lateinit var tasks: HiddenTasks
    private lateinit var displays: HiddenDisplayController
    private lateinit var capture: HiddenCapture
    private lateinit var input: HiddenInputController
    private enum class DisplayPolicy { PhysicalAllowed, VirtualOnly }
    private val owners = ConcurrentHashMap<String, DisplayPolicy>()
    private val output = System.out
    private lateinit var context: Context
    private lateinit var processLockFile: java.io.RandomAccessFile
    private lateinit var processLock: java.nio.channels.FileLock
    private val unlocks = ConcurrentHashMap<String, AtomicBoolean>()

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) throw IllegalArgumentException("Missing app package.")
        val lockPath = "/data/local/tmp/mybot-device-control-" + android.os.Process.myUid() / 100000 + ".lock"
        processLockFile = java.io.RandomAccessFile(lockPath, "rw")
        android.system.Os.chmod(lockPath, 384)
        processLock = processLockFile.channel.lock()
        Looper.prepareMainLooper()
        val handler = Handler(Looper.getMainLooper())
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
        tasks = HiddenTasks()
        val inputMethod = ComponentName(args[0], "com.zoffl.mybot.device.AdbInputMethod").flattenToShortString()
        displays = HiddenDisplayController(context, tasks, handler, commands, inputMethod, ::send)
        capture = HiddenCapture(context, displays)
        input = HiddenInputController(context, tasks, displays, args[0])
        input.recoverInput()
        if (args.size > 1 && args[1] == "--recover") {
            kotlin.system.exitProcess(0)
        }
        tasks.tasks()
        send(JSONObject().put("event", "ready"))
        Thread(::serve, "mybot-hidden-protocol").start()
        commands.scheduleWithFixedDelay(displays::monitor, 200, 200, TimeUnit.MILLISECONDS)
        Looper.loop()
    }

    private fun serve() {
        try {
            BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8)).use { input ->
                while (true) {
                    val request = JSONObject(readLine(input) ?: break)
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
                                    throw HiddenCommandFailure("policy_denied", "Physical unlock is unavailable.")
                                }
                                unlocker = dependencies.get<ScreenUnlock> { org.koin.core.parameter.parametersOf(cancelled) }
                                val arguments = request.getJSONObject("args")
                                val secret = arguments.getString("secret").toCharArray()
                                arguments.remove("secret")
                                if (!unlocker.unlock(arguments.getString("kind"), secret)) {
                                    throw IllegalStateException("screen_unlock_failed")
                                }
                                result = JSONObject().put("unlocked", true)
                            } else result = this@HiddenAppServer.input.preservingFocus(request) { execute(request) }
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
                            val code = if (cause is HiddenCommandFailure) cause.code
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
                input.recoverInput()
            } catch (ignored: Exception) {
            }
            displays.close()
            kotlin.system.exitProcess(0)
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

    private fun execute(request: JSONObject): JSONObject {
        val operation = request.getString("operation")
        val owner = request.optString("owner")
        val args = request.optJSONObject("args")
        if (operation == "ping") return JSONObject()
        if (owner.isEmpty() || owner.length > 128) throw IllegalArgumentException("Invalid hidden owner.")
        if (operation == "clear") {
            displays.releaseOwner(owner)
            return JSONObject()
        }
        if (operation == "bind-owner") {
            val policy = DisplayPolicy.valueOf(args!!.getString("policy"))
            val existing = owners.putIfAbsent(owner, policy)
            if (existing != null && existing != policy) throw HiddenCommandFailure("policy_denied", "Owner policy cannot change.")
            return JSONObject()
        }
        val policy = owners[owner] ?: throw HiddenCommandFailure("invalid_owner", "Owner is not registered.")
        val strict = policy == DisplayPolicy.VirtualOnly
        if (strict && (operation == "visible-launch" || operation == "press" && args!!.optString("action") != "back")) {
            throw HiddenCommandFailure("policy_denied", "Only virtual app actions are available.")
        }
        val target = displays.owned(owner)
        if (operation == "launch") {
            return displays.launchChecked(owner, args ?: JSONObject())
        }
        if (operation == "visible-launch") {
            try {
                val launch = HiddenIntents.parse(context, args!!).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val options = android.app.ActivityOptions.makeBasic()
                options.launchDisplayId = 0
                val result = Class.forName("android.app.IActivityTaskManager").getMethod("startActivityAsUser",
                    Class.forName("android.app.IApplicationThread"), String::class.java, String::class.java, Intent::class.java, String::class.java,
                    IBinder::class.java, String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Class.forName("android.app.ProfilerInfo"), Bundle::class.java, Int::class.javaPrimitiveType)
                    .invoke(tasks.service, null, "com.android.shell", null, launch, launch.type, null, null, 0, 0, null, options.toBundle(), android.os.Process.myUid() / 100000) as Int
                if (result < 0) throw IllegalStateException("Android rejected the intent with result $result")
            } catch (error: Exception) {
                var cause: Throwable = error
                while (cause is InvocationTargetException && cause.cause != null) cause = cause.cause!!
                throw HiddenCommandFailure("intent_failed", cause)
            }
            displays.releaseOwner(owner)
            return JSONObject().put("performed", true)
        }
        if (strict && (target == null || target.displayId <= 0)) throw HiddenCommandFailure("hidden_target_required", "Launch an app on a virtual display first.")
        if (target != null) displays.guard(target)
        val displayId = target?.displayId ?: 0
        if (operation == "display") return if (target == null) capture.geometry(displayId) else displays.describe(target)
        if (operation == "capture") return capture.capture(target, displayId)
        val geometry = capture.geometry(displayId)
        if (args != null && args.has("screenWidth") && (args.getInt("screenWidth") != geometry.getInt("screenWidth") || args.getInt("screenHeight") != geometry.getInt("screenHeight") || args.getInt("rotation") != geometry.getInt("rotation"))) throw IllegalStateException("stale_screenshot")
        input.perform(target, displayId, operation, args, geometry)
        return JSONObject().put("performed", true)
    }

    private fun send(message: JSONObject) {
        synchronized(output) {
            output.println(message)
            output.flush()
        }
    }
}
