package com.zoffl.mybot.service.device

import android.annotation.SuppressLint
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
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
import java.io.InputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.net.Socket
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.json.JSONException
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import android.os.Process
import android.system.Os
import kotlin.system.exitProcess
import android.app.ActivityOptions
import android.util.Log
import com.zoffl.mybot.gateway.device.AndroidKeyguard
import com.zoffl.mybot.di.IoDispatcher
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenCapture
import com.zoffl.mybot.gateway.device.HiddenDisplayController
import com.zoffl.mybot.gateway.device.HiddenInputController
import com.zoffl.mybot.gateway.device.HiddenIntents
import com.zoffl.mybot.gateway.device.InstalledApps
import com.zoffl.mybot.gateway.device.HiddenTasks
import com.zoffl.mybot.gateway.device.ScreenUnlock
import com.zoffl.mybot.gateway.device.UnlockDeadline
import com.zoffl.mybot.gateway.device.UnlockPhase
import com.zoffl.mybot.stateful.settings.CredentialKind
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.runBlocking
import com.zoffl.mybot.gateway.device.readBoundedLine
import com.zoffl.mybot.gateway.device.authenticateHelperApp

@SuppressLint("PrivateApi")
class HiddenAppServer {
    private val commands = Executors.newSingleThreadScheduledExecutor()
    private val ioDispatcher = IoDispatcher()
    private lateinit var tasks: HiddenTasks
    private lateinit var displays: HiddenDisplayController
    private lateinit var capture: HiddenCapture
    private lateinit var input: HiddenInputController
    private val owners = ConcurrentHashMap<String, DisplayPolicy>()
    private var output = System.out
    private var protocolInput: InputStream = System.`in`
    private var callback: Socket? = null
    private lateinit var context: Context
    private lateinit var processLockFile: RandomAccessFile
    private lateinit var processLock: FileLock
    private val pendingCommands = ConcurrentHashMap<String, PendingCommand>()

    private inner class PendingCommand(
        private val id: String,
        private val operation: String,
        private val request: JSONObject,
    ) {
        private val cancelled = AtomicBoolean()
        private val unlocking = operation == "unlock-screen"
        val task = FutureTask { respond() }

        fun cancel() {
            cancelled.set(true)
            task.cancel(!unlocking && operation != "type" && operation != "editor-action" && operation != "clear")
        }

        private fun respond() {
            try {
                if (cancelled.get()) return
                val reply = if (unlocking) unlockReply(request, cancelled) else commandReply(request, operation)
                if (!cancelled.get()) send(reply.put("id", id))
            } finally {
                if (unlocking) request.remove("args")
                pendingCommands.remove(id, this)
            }
        }
    }

    private fun run(args: Array<String>) {
        val started = try {
            if (args.getOrNull(1) == "--callback") {
                connectCallback(args).handleFailure { exitProcess(1) }
            }
            initialize(args)
        }
        catch (error: Exception) { Result.Failure(nativeFailure(error, "adb_failed")) }
        catch (error: LinkageError) { Result.Failure(nativeFailure(error, "adb_failed")) }
        when (started) {
            is Result.Success -> if (started.value) Looper.loop() else exitProcess(0)
            is Result.Failure -> {
                send(JSONObject().put("event", "failed").put("message", started.error.message))
                exitProcess(1)
            }
        }
    }

    private fun initialize(args: Array<String>): Result<Boolean, DeviceError> {
        if (args.isEmpty()) return Result.Failure(DeviceError("invalid_arguments", "Missing app package."))
        val lockPath = "/data/local/tmp/mybot-device-control-" + Process.myUid() / 100000 + ".lock"
        processLockFile = RandomAccessFile(lockPath, "rw")
        Os.chmod(lockPath, 384)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val acquired = processLockFile.channel.tryLock()
            if (acquired != null) {
                processLock = acquired
                break
            }
            if (System.nanoTime() >= deadline) return Result.Failure(DeviceError("adb_failed", "The previous Android debugging helper has not stopped."))
            Thread.sleep(25)
        }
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
        tasks = HiddenTasks.create().getOrElse { return Result.Failure(it) }
        val inputMethod = ComponentName(args[0], "com.zoffl.mybot.service.device.AdbInputMethod").flattenToShortString()
        displays = HiddenDisplayController(context, tasks, handler, commands, inputMethod, ::send)
        capture = HiddenCapture(context, displays)
        input = HiddenInputController(context, tasks, displays, args[0])
        input.recoverInput().handleFailure { return Result.Failure(it) }
        if (args.size > 1 && args[1] == "--recover") {
            return Result.Success(false)
        }
        tasks.tasks().handleFailure { return Result.Failure(it) }
        send(JSONObject().put("event", "ready"))
        Thread(::serve, "mybot-hidden-protocol").start()
        commands.scheduleWithFixedDelay(displays::monitor, 200, 200, TimeUnit.MILLISECONDS)
        return Result.Success(true)
    }

    private fun connectCallback(args: Array<String>): Result<Unit, DeviceError> {
        val port = args.getOrNull(2)?.toIntOrNull()
        val secret = args.getOrNull(3)
        if (args.size != 4 || port == null || port !in 1..65535 || secret == null || !secret.matches(Regex("[0-9a-f]{64}"))) {
            return Result.Failure(DeviceError("invalid_arguments", "Invalid Android debugging callback."))
        }
        val socket = Socket()
        callback = socket
        socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
        socket.soTimeout = 5_000
        authenticateHelperApp(socket, secret).handleFailure {
            socket.close()
            return Result.Failure(DeviceError("adb_failed", it))
        }
        socket.soTimeout = 0
        protocolInput = socket.getInputStream()
        output = PrintStream(socket.getOutputStream(), true, StandardCharsets.UTF_8.name())
        return Result.Success(Unit)
    }

    private fun serve() {
        try {
            BufferedReader(InputStreamReader(protocolInput, StandardCharsets.UTF_8)).use { input ->
                while (true) {
                    val source = readBoundedLine(input, 1_048_576, DeviceError("invalid_arguments", "Hidden request is too large.")).getOrElse { continue } ?: break
                    val request = try { JSONObject(source) } catch (_: JSONException) { continue }
                    val id = request.opt("id") as? String ?: continue
                    val operation = request.optString("operation")
                    if (operation == "cancel") {
                        pendingCommands.remove(id)?.cancel()
                        continue
                    }
                    val command = PendingCommand(id, operation, request)
                    if (pendingCommands.putIfAbsent(id, command) == null) commands.execute(command.task)
                }
            }
        } catch (ignored: Exception) {
        } finally {
            pendingCommands.values.forEach { it.cancel() }
            commands.shutdownNow()
            try {
                commands.awaitTermination(8, TimeUnit.SECONDS)
                input.recoverInput().handleFailure { Log.w("HiddenAppServer", "${it.code}: ${it.message}") }
            } catch (ignored: Exception) {
            }
            displays.close()
            callback?.close()
            exitProcess(0)
        }
    }

    private fun commandReply(request: JSONObject, operation: String): JSONObject {
        val errorCode = if (operation == "launch") "hidden_launch_failed" else "adb_failed"
        val result = try {
            execute(request)
        } catch (error: Exception) {
            Result.Failure(nativeFailure(error, errorCode))
        } catch (error: LinkageError) {
            Result.Failure(nativeFailure(error, errorCode))
        }
        return when (result) {
            is Result.Success -> JSONObject().put("ok", true).put("result", result.value)
            is Result.Failure -> {
                val failure = JSONObject().put("code", result.error.code).put("message", result.error.message)
                JSONObject().put("ok", false).put("error", failure)
            }
        }
    }

    private fun unlockReply(request: JSONObject, cancelled: AtomicBoolean): JSONObject {
        fun failure(phase: UnlockPhase) = JSONObject().put("ok", false).put("error", JSONObject()
            .put("code", "screen_unlock_failed").put("stage", phase.wireName)
            .put("message", "Screen unlock was not confirmed. Replace the screen credential in Settings."))

        if (owners[request.optString("owner")] != DisplayPolicy.PhysicalAllowed) return failure(UnlockPhase.Initialization)
        val arguments = request.remove("args") as? JSONObject ?: return failure(UnlockPhase.Initialization)
        val kind = CredentialKind.entries.firstOrNull { it.name == arguments.opt("kind") } ?: return failure(UnlockPhase.Initialization)
        val secret = (arguments.remove("secret") as? String)?.toCharArray() ?: return failure(UnlockPhase.Initialization)
        try {
            val valid = when (kind) {
                CredentialKind.None -> secret.isEmpty()
                CredentialKind.Password -> secret.size in 4..64 && secret.none { it.isISOControl() }
                CredentialKind.Pin -> secret.size in 4..64 && secret.all { it in '0'..'9' }
            }
            if (!valid) return failure(UnlockPhase.Initialization)
            val time = UnlockDeadline(cancelled)
            val unlock = ScreenUnlock(AndroidKeyguard(context, time), time, ioDispatcher)
            return when (val result = runBlocking { unlock.unlock(kind, secret) }) {
                is Result.Success -> JSONObject().put("ok", true).put("result", JSONObject().put("unlocked", true))
                is Result.Failure -> failure(result.error)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return failure(UnlockPhase.Initialization)
        } catch (_: LinkageError) {
            return failure(UnlockPhase.Initialization)
        } finally {
            secret.fill('\u0000')
        }
    }

    private fun execute(request: JSONObject): Result<JSONObject, DeviceError> {
        val operation = request.getString("operation")
        val owner = request.optString("owner")
        val args = request.optJSONObject("args")
        if (operation == "ping") return Result.Success(JSONObject())
        if (owner.isEmpty() || owner.length > 128) return Result.Failure(DeviceError("adb_failed", "Invalid hidden owner."))
        if (operation == "clear") {
            displays.releaseOwner(owner)
            return Result.Success(JSONObject())
        }
        if (operation == "bind-owner") {
            val policy = DisplayPolicy.entries.firstOrNull { it.name == args?.optString("policy") }
                ?: return Result.Failure(DeviceError("adb_failed", "Invalid display policy."))
            val existing = owners.putIfAbsent(owner, policy)
            if (existing != null && existing != policy) return Result.Failure(DeviceError("policy_denied", "Owner policy cannot change."))
            return Result.Success(JSONObject())
        }
        val policy = owners[owner] ?: return Result.Failure(DeviceError("invalid_owner", "Owner is not registered."))
        if (operation == "apps") return InstalledApps.query(context, args?.optString("query").orEmpty())
        val strict = policy == DisplayPolicy.VirtualOnly
        if (strict && (operation == "visible-launch" || operation == "press" && args?.optString("action") != "back")) return Result.Failure(DeviceError("policy_denied", "Only virtual app actions are available."))
        val target = displays.owned(owner)
        if (operation == "launch") return displays.launchChecked(owner, args ?: JSONObject())
        if (operation == "visible-launch") {
            try {
                val launch = HiddenIntents.parse(context, args ?: JSONObject()).getOrElse { return Result.Failure(it.copy(code = "intent_failed")) }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val options = ActivityOptions.makeBasic()
                options.launchDisplayId = 0
                val result = Class.forName("android.app.IActivityTaskManager").getMethod("startActivityAsUser",
                    Class.forName("android.app.IApplicationThread"), String::class.java, String::class.java, Intent::class.java, String::class.java,
                    IBinder::class.java, String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Class.forName("android.app.ProfilerInfo"), Bundle::class.java, Int::class.javaPrimitiveType)
                    .invoke(tasks.service, null, "com.android.shell", null, launch, launch.type, null, null, 0, 0, null, options.toBundle(), Process.myUid() / 100000) as Int
                if (result < 0) return Result.Failure(DeviceError("intent_failed", "Android rejected the intent with result $result"))
            } catch (error: Exception) {
                return Result.Failure(nativeFailure(error, "intent_failed").copy(code = "intent_failed"))
            }
            displays.releaseOwner(owner)
            return Result.Success(JSONObject().put("performed", true))
        }
        if (args != null && args.has("targetGeneration") && displays.owned(owner, args.getLong("targetGeneration")) == null) {
            return Result.Failure(DeviceError("hidden_target_required", "The hidden target changed. Launch the app again."))
        }
        if (strict && (target == null || target.state.value.displayId <= 0)) return Result.Failure(DeviceError("hidden_target_required", "Launch an app on a virtual display first."))
        if (target != null) displays.guard(target).handleFailure { return Result.Failure(it) }
        val displayId = target?.state?.value?.displayId ?: 0
        if (operation == "display") return if (target == null) capture.geometry(displayId) else displays.describe(target)
        if (operation == "capture") return capture.capture(target, displayId)
        val geometry = capture.geometry(displayId).getOrElse { error ->
            if (error.code == "display_unavailable" && target != null && (operation == "type" || operation == "editor-action")) {
                displays.guard(target).handleFailure { return Result.Failure(it) }
            }
            return Result.Failure(error)
        }
        if (args != null && args.has("screenWidth") && (args.getInt("screenWidth") != geometry.getInt("screenWidth") || args.getInt("screenHeight") != geometry.getInt("screenHeight") || args.getInt("rotation") != geometry.getInt("rotation"))) return Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
        input.perform(target, displayId, operation, args, geometry).handleFailure { return Result.Failure(it) }
        return Result.Success(JSONObject().put("performed", true))
    }

    private fun nativeFailure(error: Throwable, fallback: String): DeviceError {
        var cause = error
        while (cause is InvocationTargetException && cause.cause != null) cause = cause.cause!!
        val message = cause.message ?: cause.toString()
        val code = if (message.matches(Regex("[a-z_]+"))) message else fallback
        return DeviceError(code, message)
    }

    private fun send(message: JSONObject) {
        synchronized(output) {
            output.println(message)
            output.flush()
        }
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) = HiddenAppServer().run(args)
    }
}
