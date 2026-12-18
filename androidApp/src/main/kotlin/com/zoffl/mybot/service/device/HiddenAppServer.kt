package com.zoffl.mybot.service.device

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.zoffl.mybot.gateway.device.AndroidKeyguard
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenDisplayController
import com.zoffl.mybot.gateway.device.HiddenDisplayGeometry
import com.zoffl.mybot.gateway.device.HiddenPreviewEvent
import com.zoffl.mybot.gateway.device.HiddenInputAction
import com.zoffl.mybot.gateway.device.HiddenInputController
import com.zoffl.mybot.gateway.device.HiddenInputProviderGateway
import com.zoffl.mybot.gateway.device.HiddenIntents
import com.zoffl.mybot.gateway.device.HiddenShell
import com.zoffl.mybot.gateway.device.HiddenTasks
import com.zoffl.mybot.gateway.device.InstalledApps
import com.zoffl.mybot.gateway.device.IntentExtraValue
import com.zoffl.mybot.gateway.device.IntentLaunchSpec
import com.zoffl.mybot.gateway.device.ScreenUnlock
import com.zoffl.mybot.gateway.device.UnlockPhase
import com.zoffl.mybot.gateway.device.authenticateHelperApp
import com.zoffl.mybot.gateway.device.readBoundedLine
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PrintStream
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileLock
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

@SuppressLint("PrivateApi")
class HiddenAppServer(private val imeClassName: String = "com.zoffl.mybot.service.device.AdbInputMethod") {
    private val ioDispatcher = AppDispatchers().io
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val commandMutex = Mutex()
    private val previewMutex = Mutex()
    private val writeLock = Any()
    private val owners = ConcurrentHashMap<String, DisplayPolicy>()
    private val pendingCommands = ConcurrentHashMap<String, Job>()

    private lateinit var shell: HiddenShell
    private lateinit var tasks: HiddenTasks
    private lateinit var displays: HiddenDisplayController
    private lateinit var input: HiddenInputController
    private lateinit var installedApps: InstalledApps
    private lateinit var inputProviderUri: Uri
    private lateinit var previewProviderUri: Uri
    private lateinit var providerGateway: HiddenInputProviderGateway
    private lateinit var context: Context

    private var output: PrintStream = System.out
    private var protocolInput: InputStream = System.`in`
    private var callback: Socket? = null
    private var reconnectListener: ServerSocket? = null
    private var reconnectSecret: String? = null
    @Volatile private var shutdownRequested = false
    private var processLockFile: RandomAccessFile? = null
    private var processLock: FileLock? = null
    private var processPidFile: File? = null

    private fun run(args: Array<String>) {
        val started = try {
            runBlocking {
                if (args.getOrNull(1) == "--callback") {
                    connectCallback(args).handleFailure { exitProcess(1) }
                }
                initialize(args)
            }
        } catch (error: Exception) {
            Result.Failure(nativeFailure(error, "adb_failed"))
        } catch (error: LinkageError) {
            Result.Failure(nativeFailure(error, "adb_failed"))
        }
        when (started) {
            is Result.Success -> if (started.value) Looper.loop() else { releaseProcessLock(); exitProcess(0) }
            is Result.Failure -> {
                send(JSONObject().put("event", "failed").put("message", started.error.message))
                releaseProcessLock()
                exitProcess(1)
            }
        }
    }

    private suspend fun initialize(args: Array<String>): Result<Boolean, DeviceError> {
        if (args.isEmpty()) return Result.Failure(DeviceError("invalid_arguments", "Missing app package."))
        val userId = Process.myUid() / 100000
        val lockPath = "/data/local/tmp/mybot-device-control-$userId.lock"
        val pidFile = File("/data/local/tmp/mybot-device-control-$userId.pid")
        processPidFile = pidFile
        val file = RandomAccessFile(lockPath, "rw")
        processLockFile = file
        Os.chmod(lockPath, 384)
        var waitedMs = 0L
        var signaledTerm = false
        var signaledKill = false
        while (true) {
            val acquired = file.channel.tryLock()
            if (acquired != null) { processLock = acquired; break }
            if (args.getOrNull(1) == "--callback") {
                if (!signaledTerm && waitedMs >= 500L) {
                    signaledTerm = true
                    signalPreviousHelper(pidFile, OsConstants.SIGTERM)
                } else if (!signaledKill && waitedMs >= 2_500L) {
                    signaledKill = true
                    signalPreviousHelper(pidFile, OsConstants.SIGKILL)
                }
            }
            if (waitedMs >= 5_000L) return Result.Failure(DeviceError("adb_failed", "The previous Android debugging helper has not stopped."))
            delay(25.milliseconds)
            waitedMs += 25L
        }
        captureResult("Write helper pid.") {
            pidFile.writeText(Process.myPid().toString())
            Os.chmod(pidFile.absolutePath, 384)
        }.handleFailure { }
        Looper.prepareMainLooper()
        val mainHandler = Handler(Looper.getMainLooper())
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
        shell = HiddenShell(ioDispatcher)
        tasks = HiddenTasks.create(ioDispatcher).getOrElse { return Result.Failure(it) }
        installedApps = InstalledApps(context, ioDispatcher)
        val inputMethod = ComponentName(args[0], imeClassName).flattenToShortString()
        inputProviderUri = Uri.parse("content://${args[0]}.adb-input")
        previewProviderUri = Uri.parse("content://${args[0]}.preview-frame")
        providerGateway = HiddenInputProviderGateway(ioDispatcher)
        displays = HiddenDisplayController(context, tasks, mainHandler, inputMethod, shell, ioDispatcher)
        input = HiddenInputController(context, tasks, displays, shell, providerGateway, inputMethod, inputProviderUri, ioDispatcher)
        input.recoverInput().handleFailure { return Result.Failure(it) }
        if (args.size > 1 && args[1] == "--recover") return Result.Success(false)
        tasks.tasks().handleFailure { return Result.Failure(it) }
        scope.launch {
            displays.takeovers.collect { event ->
                send(JSONObject().put("event", "takeover").put("owner", event.owner).put("generation", event.generation))
            }
        }
        scope.launch {
            displays.previewEvents.collect { event ->
                when (event) {
                    HiddenPreviewEvent.Inactive -> send(JSONObject().put("event", "preview-inactive"))
                    is HiddenPreviewEvent.Active -> send(
                        JSONObject()
                            .put("event", "preview-active")
                            .put("width", event.width)
                            .put("height", event.height),
                    )
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(200.milliseconds)
                displays.monitor()
            }
        }
        if (args.getOrNull(1) == "--callback") {
            reconnectListener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            reconnectSecret = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        }
        send(readyEvent())
        scope.launch { runConnectionLoop() }
        return Result.Success(true)
    }

    private suspend fun connectCallback(args: Array<String>): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        val port = args.getOrNull(2)?.toIntOrNull()
        val secret = args.getOrNull(3)
        if (args.size != 4 || port == null || port !in 1..65535 || secret == null || !secret.matches(Regex("[0-9a-f]{64}"))) {
            return@withContext Result.Failure(DeviceError("invalid_arguments", "Invalid Android debugging callback."))
        }
        val socket = Socket()
        var connected = false
        try {
            socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
            socket.soTimeout = 5_000
            authenticateHelperApp(socket, secret, ioDispatcher).handleFailure { return@withContext Result.Failure(DeviceError("adb_failed", it)) }
            socket.soTimeout = 0
            callback = socket
            protocolInput = socket.getInputStream()
            synchronized(writeLock) { output = PrintStream(socket.getOutputStream(), true, StandardCharsets.UTF_8.name()) }
            connected = true
            Result.Success(Unit)
        } finally {
            if (!connected) captureResult("Close callback socket.") { socket.close() }
        }
    }

    private fun readyEvent(): JSONObject = JSONObject().put("event", "ready").apply {
        val listener = reconnectListener
        val secret = reconnectSecret
        if (listener != null && secret != null) {
            put("reconnectPort", listener.localPort)
            put("reconnectSecret", secret)
            val classpath = Os.getenv("CLASSPATH").orEmpty().ifEmpty { System.getProperty("java.class.path").orEmpty() }
            if (classpath.isNotEmpty()) put("sourceDir", classpath)
        }
    }

    private suspend fun runConnectionLoop() {
        var exitCode = 0
        try {
            while (scope.isActive && !shutdownRequested) {
                val loopError = serveCurrentConnection()
                if (loopError != 0) exitCode = loopError
                resetClientConnection()
                if (shutdownRequested || !displays.isAlwaysOn() || reconnectListener == null) break
                displays.releaseCurrentOwner()
                if (!acceptReconnection()) break
                exitCode = 0
                send(readyEvent())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            resetClientConnection()
            captureResult("Close reconnect listener.") { reconnectListener?.close() }
            reconnectListener = null
            captureResult("Close displays.") { displays.close() }
            releaseProcessLock()
            scope.cancel()
            exitProcess(exitCode)
        }
    }

    private suspend fun serveCurrentConnection(): Int {
        var exitCode = 0
        try {
            BufferedReader(InputStreamReader(protocolInput, StandardCharsets.UTF_8)).use { reader ->
                while (scope.isActive && !shutdownRequested) {
                    val source = readBoundedLine(reader, 1_048_576, DeviceError("invalid_arguments", "Hidden request is too large."), ioDispatcher)
                        .getOrElse { continue } ?: break
                    val request = try { JSONObject(source) } catch (_: JSONException) { continue }
                    val id = request.opt("id") as? String ?: continue
                    val operation = request.optString("operation")
                    if (operation == "cancel") {
                        pendingCommands.remove(id)?.cancel()
                        continue
                    }
                    if (operation == "shutdown") {
                        shutdownRequested = true
                        send(JSONObject().put("id", id).put("ok", true).put("result", JSONObject()))
                        break
                    }
                    if (operation == "preview") {
                        val enabled = request.optJSONObject("args")?.optBoolean("enabled", false) == true
                        scope.launch {
                            val reply = previewMutex.withLock { previewReply(enabled) }
                            if (isActive) send(reply.put("id", id))
                        }
                        continue
                    }
                    if (operation == "virtual-screen-policy") {
                        val alwaysOn = request.optJSONObject("args")?.optBoolean("alwaysOn", false) == true
                        scope.launch {
                            displays.setAlwaysOn(alwaysOn)
                            if (isActive) send(JSONObject().put("id", id).put("ok", true).put("result", JSONObject()))
                        }
                        continue
                    }
                    lateinit var job: Job
                    job = scope.launch {
                        try {
                            val reply = commandMutex.withLock {
                                if (operation == "unlock-screen") unlockReply(request) else commandReply(request, operation)
                            }
                            if (isActive) send(reply.put("id", id))
                        } finally {
                            if (operation == "unlock-screen") request.remove("args")
                            pendingCommands.remove(id, job)
                        }
                    }
                    if (pendingCommands.putIfAbsent(id, job) != null) job.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("HiddenAppServer", error.message ?: "Hidden protocol failed.")
            exitCode = 1
        }
        return exitCode
    }

    private suspend fun resetClientConnection() {
        displays.setPreviewSink(null)
        pendingCommands.values.forEach { it.cancel() }
        pendingCommands.clear()
        owners.clear()
        captureResult("Recover input.") { input.recoverInput().handleFailure { Log.w("HiddenAppServer", "${it.code}: ${it.message}") } }
        val active = callback
        callback = null
        active?.let { sock -> captureResult("Close callback.") { sock.close() } }
    }

    private suspend fun acceptReconnection(): Boolean {
        val listener = reconnectListener ?: return false
        val secret = reconnectSecret ?: return false
        while (scope.isActive && !shutdownRequested) {
            val client = try {
                runInterruptible(ioDispatcher) { listener.accept() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return false
            }
            var accepted = false
            try {
                client.soTimeout = 10_000
                val auth = authenticateHelperApp(client, secret, ioDispatcher)
                if (auth is Result.Success) {
                    client.soTimeout = 0
                    synchronized(writeLock) {
                        callback = client
                        protocolInput = client.getInputStream()
                        output = PrintStream(client.getOutputStream(), true, StandardCharsets.UTF_8.name())
                    }
                    accepted = true
                    return true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            } finally {
                if (!accepted) captureResult("Close rejected reconnect socket.") { client.close() }
            }
        }
        return false
    }

    private fun signalPreviousHelper(pidFile: File, signal: Int) {
        captureResult("Signal previous helper.") {
            if (!pidFile.exists()) return@captureResult
            val pid = pidFile.readText().trim().toIntOrNull() ?: return@captureResult
            if (pid <= 1 || pid == Process.myPid()) return@captureResult
            val cmdline = File("/proc/$pid/cmdline").takeIf { it.exists() }?.readText().orEmpty()
            if (cmdline.contains("HiddenAppServer")) Os.kill(pid, signal)
        }.handleFailure { }
    }

    private fun releaseProcessLock() {
        val pidFile = processPidFile
        processPidFile = null
        if (pidFile != null) {
            captureResult("Remove helper pid.") {
                if (pidFile.exists() && pidFile.readText().trim() == Process.myPid().toString()) {
                    pidFile.delete()
                }
            }.handleFailure { }
        }
        processLock?.let { lock -> captureResult("Release lock.") { if (lock.isValid) lock.release() } }
        processLock = null
        processLockFile?.let { file -> captureResult("Close lock file.") { file.close() } }
        processLockFile = null
    }

    private suspend fun previewReply(enabled: Boolean): JSONObject {
        if (!enabled) {
            displays.setPreviewSink(null)
            return JSONObject().put("ok", true).put("result", JSONObject())
        }
        return when (val result = providerGateway.openPreviewSession(previewProviderUri)) {
            is Result.Success -> {
                displays.setPreviewSink(result.value)
                JSONObject().put("ok", true).put("result", JSONObject())
            }
            is Result.Failure -> JSONObject()
                .put("ok", false)
                .put("error", JSONObject().put("code", result.error.code).put("message", result.error.message))
        }
    }

    private suspend fun commandReply(request: JSONObject, operation: String): JSONObject {
        val errorCode = if (operation == "launch") "hidden_launch_failed" else "adb_failed"
        val result = try {
            execute(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(nativeFailure(error, errorCode))
        } catch (error: LinkageError) {
            Result.Failure(nativeFailure(error, errorCode))
        }
        return when (result) {
            is Result.Success -> JSONObject().put("ok", true).put("result", result.value)
            is Result.Failure -> JSONObject().put("ok", false).put("error", JSONObject().put("code", result.error.code).put("message", result.error.message))
        }
    }

    private suspend fun unlockReply(request: JSONObject): JSONObject {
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
            val unlock = ScreenUnlock(AndroidKeyguard(context, shell, ioDispatcher), ioDispatcher)
            return when (val result = unlock.unlock(kind, secret)) {
                is Result.Success -> JSONObject().put("ok", true).put("result", JSONObject().put("unlocked", true))
                is Result.Failure -> failure(result.error)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return failure(UnlockPhase.Initialization)
        } catch (_: LinkageError) {
            return failure(UnlockPhase.Initialization)
        } finally {
            secret.fill('\u0000')
        }
    }

    private suspend fun execute(request: JSONObject): Result<JSONObject, DeviceError> {
        val operation = request.getString("operation")
        val owner = request.optString("owner")
        val args = request.optJSONObject("args")
        if (operation == "ping") return Result.Success(JSONObject())
        if (owner.isEmpty() || owner.length > 128) return Result.Failure(DeviceError("adb_failed", "Invalid hidden owner."))
        if (operation == "clear") { displays.releaseOwner(owner); return Result.Success(JSONObject()) }
        if (operation == "bind-owner") {
            val policy = DisplayPolicy.entries.firstOrNull { it.name == args?.optString("policy") }
                ?: return Result.Failure(DeviceError("adb_failed", "Invalid display policy."))
            val existing = owners.putIfAbsent(owner, policy)
            if (existing != null && existing != policy) return Result.Failure(DeviceError("policy_denied", "Owner policy cannot change."))
            return Result.Success(JSONObject())
        }
        val policy = owners[owner] ?: return Result.Failure(DeviceError("invalid_owner", "Owner is not registered."))
        if (operation == "apps") {
            val apps = installedApps.query(args?.optString("query").orEmpty()).getOrElse { return Result.Failure(it) }
            val arr = JSONArray()
            apps.forEach { app ->
                val launchers = JSONArray()
                app.launchers.forEach { l -> launchers.put(JSONObject().put("name", l.name).put("component", l.component)) }
                arr.put(JSONObject().put("name", app.name).put("package", app.packageName).put("launchers", launchers))
            }
            return Result.Success(JSONObject().put("apps", arr))
        }
        val strict = policy == DisplayPolicy.VirtualOnly
        if (strict && (operation == "visible-launch" || operation == "press" && args?.optString("action") != "back")) {
            return Result.Failure(DeviceError("policy_denied", "Only virtual app actions are available."))
        }
        if (operation == "launch") {
            val spec = parseIntentSpec(args ?: JSONObject()).getOrElse { return Result.Failure(it) }
            val launch = displays.launchChecked(owner, spec).getOrElse { return Result.Failure(it) }
            return Result.Success(JSONObject().put("displayId", launch.geometry.displayId).put("taskId", launch.taskId)
                .put("screenWidth", launch.geometry.screenWidth).put("screenHeight", launch.geometry.screenHeight)
                .put("rotation", launch.geometry.rotation).put("hidden", launch.hidden).put("generation", launch.generation))
        }
        if (operation == "visible-launch") {
            val spec = parseIntentSpec(args ?: JSONObject()).getOrElse { return Result.Failure(it.copy(code = "intent_failed")) }
            val launch = HiddenIntents.build(context, spec).getOrElse { return Result.Failure(it.copy(code = "intent_failed")) }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            tasks.startVisibleActivity(launch).handleFailure { return Result.Failure(it) }
            displays.releaseOwner(owner)
            return Result.Success(JSONObject().put("performed", true))
        }
        val expectedGen = args?.takeIf { it.has("targetGeneration") }?.getLong("targetGeneration")
        if (operation == "display") {
            val desc = displays.describeOwner(owner, expectedGen, strict).getOrElse { return Result.Failure(it) }
            return Result.Success(JSONObject().put("displayId", desc.geometry.displayId).put("screenWidth", desc.geometry.screenWidth)
                .put("screenHeight", desc.geometry.screenHeight).put("rotation", desc.geometry.rotation).apply { desc.taskId?.let { put("taskId", it) } })
        }
        if (operation == "capture") {
            val cap = displays.capture(owner, expectedGen, strict).getOrElse { return Result.Failure(it) }
            return Result.Success(JSONObject().put("displayId", cap.geometry.displayId).put("screenWidth", cap.geometry.screenWidth)
                .put("screenHeight", cap.geometry.screenHeight).put("rotation", cap.geometry.rotation)
                .put("width", cap.width).put("height", cap.height).put("png", cap.pngBase64))
        }
        val expectedGeom = args?.takeIf { it.has("screenWidth") }?.let {
            HiddenDisplayGeometry(0, it.getInt("rotation"), it.getInt("screenWidth"), it.getInt("screenHeight"))
        }
        val action = parseInputAction(operation, args).getOrElse { return Result.Failure(it) }
        input.perform(owner, expectedGen, strict, expectedGeom, action).handleFailure { return Result.Failure(it) }
        return Result.Success(JSONObject().put("performed", true))
    }

    private fun parseInputAction(operation: String, args: JSONObject?): Result<HiddenInputAction, DeviceError> = when (operation) {
        "tap", "long-press", "swipe" -> {
            val a = args ?: return Result.Failure(DeviceError("invalid_arguments", "Missing gesture arguments."))
            Result.Success(HiddenInputAction.Swipe(a.getDouble("x").toFloat(), a.getDouble("y").toFloat(),
                a.getDouble("x2").toFloat(), a.getDouble("y2").toFloat(), a.getInt("durationMs")))
        }
        "press" -> Result.Success(HiddenInputAction.Press(args?.optString("action").orEmpty()))
        "type" -> {
            val a = args ?: return Result.Failure(DeviceError("invalid_arguments", "Missing type arguments."))
            Result.Success(HiddenInputAction.TypeText(a.getString("inputOwner"), a.getString("inputLease"), a.getLong("inputDeadline"), a.getString("value")))
        }
        "editor-action" -> {
            val a = args ?: return Result.Failure(DeviceError("invalid_arguments", "Missing editor-action arguments."))
            Result.Success(HiddenInputAction.EditorAction(a.getString("inputOwner"), a.getString("inputLease"), a.getLong("inputDeadline")))
        }
        else -> Result.Failure(DeviceError("invalid_arguments", "Unsupported operation."))
    }

    private fun parseIntentSpec(args: JSONObject): Result<IntentLaunchSpec, DeviceError> =
        captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid intent arguments.") }) {
            val categories = args.optJSONArray("categories")?.let { arr -> List(arr.length()) { arr.getString(it) } }.orEmpty()
            val extras = args.optJSONObject("extras")?.let { obj ->
                buildMap {
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = obj.get(k)
                        put(k, when (v) {
                            JSONObject.NULL -> IntentExtraValue.NullValue
                            is String -> IntentExtraValue.Text(v)
                            is Boolean -> IntentExtraValue.Flag(v)
                            is Int -> IntentExtraValue.IntValue(v)
                            is Long -> IntentExtraValue.LongValue(v)
                            is Number -> IntentExtraValue.DoubleValue(v.toDouble())
                            else -> IntentExtraValue.Text(v.toString())
                        })
                    }
                }
            }.orEmpty()
            IntentLaunchSpec(
                uri = args.optString("uri").takeIf { args.has("uri") && !args.isNull("uri") },
                action = args.optString("action").takeIf { args.has("action") && !args.isNull("action") },
                data = args.optString("data").takeIf { args.has("data") && !args.isNull("data") },
                type = args.optString("type").takeIf { args.has("type") && !args.isNull("type") },
                packageName = args.optString("package").takeIf { args.has("package") && !args.isNull("package") },
                component = args.optString("component").takeIf { args.has("component") && !args.isNull("component") },
                categories = categories,
                extras = extras,
            )
        }

    private fun nativeFailure(error: Throwable, fallback: String): DeviceError {
        var cause = error
        while (cause is InvocationTargetException && cause.cause != null) cause = cause.cause!!
        val message = cause.message ?: cause.toString()
        val code = if (message.matches(Regex("[a-z_]+"))) message else fallback
        return DeviceError(code, message)
    }

    private fun send(message: JSONObject) {
        synchronized(writeLock) {
            if (reconnectListener != null && callback?.isClosed != false) return
            output.println(message)
            output.flush()
        }
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) = HiddenAppServer().run(args)
    }
}
