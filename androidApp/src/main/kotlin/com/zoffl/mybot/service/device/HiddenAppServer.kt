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
import com.zoffl.mybot.gateway.device.InstalledApp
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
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
    private val credentialValidators: Map<CredentialKind, (CharArray) -> Boolean> = mapOf(
        CredentialKind.None to ::isEmptySecret,
        CredentialKind.Password to ::isValidPassword,
        CredentialKind.Pin to ::isValidPin,
    )
    private val displayPolicies: Map<String, DisplayPolicy> = buildDisplayPolicyMap()
    private val typedIntentExtraParsers: Map<Class<*>, (Any) -> IntentExtraValue> = mapOf(
        String::class.java to { IntentExtraValue.Text(it as String) },
        Boolean::class.javaObjectType to { IntentExtraValue.Flag(it as Boolean) },
        Int::class.javaObjectType to { IntentExtraValue.IntValue(it as Int) },
        Long::class.javaObjectType to { IntentExtraValue.LongValue(it as Long) },
    )
    private val inputActionParsers: Map<String, (JSONObject?) -> Result<HiddenInputAction, DeviceError>> = mapOf(
        "tap" to ::parseSwipeAction,
        "long-press" to ::parseSwipeAction,
        "swipe" to ::parseSwipeAction,
        "press" to ::parsePressAction,
        "type" to ::parseTypeAction,
        "editor-action" to ::parseEditorAction,
    )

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
            runBlocking { startWithArgs(args) }
        } catch (error: Exception) {
            Result.Failure(nativeFailure(error, "adb_failed"))
        } catch (error: LinkageError) {
            Result.Failure(nativeFailure(error, "adb_failed"))
        }
        when (started) {
            is Result.Success -> finishStartup(started.value)
            is Result.Failure -> {
                send(JSONObject().put("event", "failed").put("message", started.error.message))
                releaseProcessLock()
                exitProcess(1)
            }
        }
    }

    private fun finishStartup(keepRunning: Boolean) {
        if (keepRunning) {
            Looper.loop()
        } else {
            releaseProcessLock()
            exitProcess(0)
        }
    }

    private suspend fun startWithArgs(args: Array<String>): Result<Boolean, DeviceError> {
        connectIfCallback(args)
        return initialize(args)
    }

    private suspend fun connectIfCallback(args: Array<String>) {
        if (!isCallbackMode(args)) return
        connectCallback(args).handleFailure { exitProcess(1) }
    }

    private suspend fun initialize(args: Array<String>): Result<Boolean, DeviceError> {
        if (args.isEmpty()) return Result.Failure(DeviceError("invalid_arguments", "Missing app package."))
        acquireProcessLock(isCallbackMode(args)).handleFailure { return Result.Failure(it) }
        return initializeRuntime(args)
    }

    private fun isCallbackMode(args: Array<String>): Boolean = args.getOrNull(1) == "--callback"

    private suspend fun acquireProcessLock(callbackMode: Boolean): Result<Unit, DeviceError> {
        val userId = Process.myUid() / 100000
        val lockPath = "/data/local/tmp/mybot-device-control-$userId.lock"
        val pidFile = File("/data/local/tmp/mybot-device-control-$userId.pid")
        processPidFile = pidFile
        val file = RandomAccessFile(lockPath, "rw")
        processLockFile = file
        Os.chmod(lockPath, 384)
        waitForProcessLock(file, pidFile, callbackMode).handleFailure { return Result.Failure(it) }
        writeProcessPid(pidFile)
        return Result.Success(Unit)
    }

    private suspend fun waitForProcessLock(
        file: RandomAccessFile,
        pidFile: File,
        callbackMode: Boolean,
    ): Result<Unit, DeviceError> {
        var waitedMs = 0L
        while (shouldRetryProcessLock(file, pidFile, callbackMode, waitedMs)) {
            delay(25.milliseconds)
            waitedMs += 25L
        }
        return processLockWaitResult()
    }

    private fun shouldRetryProcessLock(
        file: RandomAccessFile,
        pidFile: File,
        callbackMode: Boolean,
        waitedMs: Long,
    ): Boolean = if (tryAcquireProcessLock(file)) {
        false
    } else {
        continueWaitingForProcessLock(callbackMode, pidFile, waitedMs)
    }

    private fun continueWaitingForProcessLock(
        callbackMode: Boolean,
        pidFile: File,
        waitedMs: Long,
    ): Boolean {
        maybeSignalStaleHelper(callbackMode, pidFile, waitedMs)
        return waitedMs < 5_000L
    }

    private fun tryAcquireProcessLock(file: RandomAccessFile): Boolean {
        val acquired = file.channel.tryLock() ?: return false
        processLock = acquired
        return true
    }

    private fun maybeSignalStaleHelper(callbackMode: Boolean, pidFile: File, waitedMs: Long) {
        if (callbackMode) signalStaleHelper(pidFile, waitedMs)
    }

    private fun processLockWaitResult(): Result<Unit, DeviceError> =
        if (processLock != null) {
            Result.Success(Unit)
        } else {
            Result.Failure(DeviceError("adb_failed", "The previous Android debugging helper has not stopped."))
        }

    private fun signalStaleHelper(pidFile: File, waitedMs: Long) {
        val signal = STALE_HELPER_SIGNALS[waitedMs] ?: return
        signalPreviousHelper(pidFile, signal)
    }

    private fun writeProcessPid(pidFile: File) {
        captureResult("Write helper pid.") {
            pidFile.writeText(Process.myPid().toString())
            Os.chmod(pidFile.absolutePath, 384)
        }.handleFailure { }
    }

    private suspend fun initializeRuntime(args: Array<String>): Result<Boolean, DeviceError> {
        Looper.prepareMainLooper()
        val mainHandler = Handler(Looper.getMainLooper())
        context = createShellContext()
        setupControllers(args[0], mainHandler).handleFailure { return Result.Failure(it) }
        return finishInitialization(args)
    }

    private fun createShellContext(): Context {
        val thread = Class.forName("android.app.ActivityThread")
        val activityThread = thread.getMethod("systemMain").invoke(null)
        val system = thread.getMethod("getSystemContext").invoke(activityThread) as Context
        val shellContext = system.createPackageContext("com.android.shell", 0)
        val attribution = shellContext.javaClass.getDeclaredField("mAttributionSource")
        attribution.isAccessible = true
        attribution.set(shellContext, AttributionSource.Builder(2000).setPackageName("com.android.shell").build())
        return object : ContextWrapper(shellContext) {
            override fun getApplicationContext(): Context = this
            override fun getOpPackageName(): String = "com.android.shell"
            override fun getAttributionSource(): AttributionSource =
                AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
        }
    }

    private suspend fun setupControllers(packageName: String, mainHandler: Handler): Result<Unit, DeviceError> {
        shell = HiddenShell(ioDispatcher)
        tasks = HiddenTasks.create(ioDispatcher).getOrElse { return Result.Failure(it) }
        installedApps = InstalledApps(context, ioDispatcher)
        val inputMethod = ComponentName(packageName, imeClassName).flattenToShortString()
        inputProviderUri = Uri.parse("content://$packageName.adb-input")
        previewProviderUri = Uri.parse("content://$packageName.preview-frame")
        providerGateway = HiddenInputProviderGateway(ioDispatcher)
        displays = HiddenDisplayController(context, tasks, mainHandler, inputMethod, shell, ioDispatcher)
        input = HiddenInputController(context, tasks, displays, shell, providerGateway, inputMethod, inputProviderUri, ioDispatcher)
        return input.recoverInput()
    }

    private suspend fun finishInitialization(args: Array<String>): Result<Boolean, DeviceError> {
        if (args.getOrNull(1) == "--recover") return Result.Success(false)
        tasks.tasks().handleFailure { return Result.Failure(it) }
        startDisplayObservers()
        if (isCallbackMode(args)) openReconnectListener()
        send(readyEvent())
        scope.launch { runConnectionLoop() }
        return Result.Success(true)
    }

    private fun startDisplayObservers() {
        scope.launch {
            displays.takeovers.collect { event ->
                send(JSONObject().put("event", "takeover").put("owner", event.owner).put("generation", event.generation))
            }
        }
        scope.launch {
            displays.previewEvents.collect { event ->
                send(previewEventMessage(event))
            }
        }
        scope.launch { monitorDisplays() }
    }

    private fun previewEventMessage(event: HiddenPreviewEvent): JSONObject = when (event) {
        HiddenPreviewEvent.Inactive -> JSONObject().put("event", "preview-inactive")
        is HiddenPreviewEvent.Active -> JSONObject()
            .put("event", "preview-active")
            .put("width", event.width)
            .put("height", event.height)
    }

    private suspend fun monitorDisplays() {
        while (currentCoroutineContext().isActive) {
            monitorDisplayStep()
        }
    }

    private suspend fun monitorDisplayStep() {
        delay(200.milliseconds)
        displays.monitor()
    }

    private fun openReconnectListener() {
        reconnectListener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        reconnectSecret = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }

    private suspend fun connectCallback(args: Array<String>): Result<Unit, DeviceError> {
        val target = parseCallbackTarget(args)
            ?: return Result.Failure(DeviceError("invalid_arguments", "Invalid Android debugging callback."))
        return withContext(ioDispatcher) { openCallbackSocket(target.first, target.second) }
    }

    private fun parseCallbackTarget(args: Array<String>): Pair<Int, String>? {
        if (args.size != 4) return null
        val port = args[2].toIntOrNull()
        val secret = args[3]
        if (!isValidCallbackPort(port) || !secret.matches(CALLBACK_SECRET_PATTERN)) return null
        return port!! to secret
    }

    private fun isValidCallbackPort(port: Int?): Boolean = port != null && port in 1..65535

    private suspend fun openCallbackSocket(port: Int, secret: String): Result<Unit, DeviceError> {
        val socket = Socket()
        var connected = false
        try {
            socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
            socket.soTimeout = 5_000
            authenticateHelperApp(socket, secret, ioDispatcher).handleFailure {
                return Result.Failure(DeviceError("adb_failed", it))
            }
            attachCallbackSocket(socket)
            connected = true
            return Result.Success(Unit)
        } finally {
            if (!connected) closeQuietly("Close callback socket.") { socket.close() }
        }
    }

    private fun attachCallbackSocket(socket: Socket) {
        socket.soTimeout = 0
        synchronized(writeLock) {
            callback = socket
            protocolInput = socket.getInputStream()
            output = PrintStream(socket.getOutputStream(), true, StandardCharsets.UTF_8.name())
        }
    }

    private fun closeQuietly(label: String, action: () -> Unit) {
        captureResult(label, action).handleFailure { }
    }

    private fun readyEvent(): JSONObject = JSONObject().put("event", "ready").apply {
        val listener = reconnectListener
        val secret = reconnectSecret
        if (listener != null && secret != null) {
            putReconnectMetadata(this, listener.localPort, secret)
        }
    }

    private fun putReconnectMetadata(event: JSONObject, port: Int, secret: String) {
        event.put("reconnectPort", port)
        event.put("reconnectSecret", secret)
        val classpath = helperClasspath()
        if (classpath.isNotEmpty()) event.put("sourceDir", classpath)
    }

    private fun helperClasspath(): String {
        val envPath = stringOrEmpty(Os.getenv("CLASSPATH"))
        return if (envPath.isEmpty()) stringOrEmpty(System.getProperty("java.class.path")) else envPath
    }

    private fun stringOrEmpty(value: String?): String = if (value == null) "" else value

    private suspend fun runConnectionLoop() {
        var exitCode = 0
        try {
            exitCode = serveConnections()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            shutdownServer(exitCode)
        }
    }

    private class ConnectionLoopState(var exitCode: Int, var keepServing: Boolean)

    private suspend fun serveConnections(): Int {
        val state = ConnectionLoopState(0, true)
        while (shouldServeConnection(state)) {
            serveConnectionIteration(state)
        }
        return state.exitCode
    }

    private fun shouldServeConnection(state: ConnectionLoopState): Boolean =
        if (state.keepServing) canContinueServing() else false

    private suspend fun serveConnectionIteration(state: ConnectionLoopState) {
        state.exitCode = mergeExitCode(state.exitCode, serveCurrentConnection())
        resetClientConnection()
        if (prepareNextConnection()) {
            state.exitCode = 0
            send(readyEvent())
        } else {
            state.keepServing = false
        }
    }

    private fun mergeExitCode(currentExitCode: Int, loopError: Int): Int =
        if (loopError != 0) loopError else currentExitCode

    private fun canContinueServing(): Boolean = scope.isActive && !shutdownRequested

    private suspend fun prepareNextConnection(): Boolean {
        if (!canReconnect()) return false
        displays.releaseCurrentOwner()
        return acceptReconnection()
    }

    private fun canReconnect(): Boolean =
        if (shutdownRequested) false else hasAlwaysOnReconnectListener()

    private fun hasAlwaysOnReconnectListener(): Boolean =
        if (displays.isAlwaysOn()) hasReconnectListener() else false

    private fun hasReconnectListener(): Boolean = reconnectListener != null

    private suspend fun shutdownServer(exitCode: Int) {
        resetClientConnection()
        val listener = reconnectListener
        reconnectListener = null
        if (listener != null) closeQuietly("Close reconnect listener.") { listener.close() }
        closeQuietly("Close displays.") { displays.close() }
        releaseProcessLock()
        scope.cancel()
        exitProcess(exitCode)
    }

    private suspend fun serveCurrentConnection(): Int = try {
        BufferedReader(InputStreamReader(protocolInput, StandardCharsets.UTF_8)).use { reader ->
            processProtocolLines(reader)
        }
        0
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("HiddenAppServer", error.message ?: "Hidden protocol failed.")
        1
    }

    private suspend fun processProtocolLines(reader: BufferedReader) {
        while (canContinueServing()) {
            val line = readBoundedLine(
                reader,
                1_048_576,
                DeviceError("invalid_arguments", "Hidden request is too large."),
                ioDispatcher,
            )
            if (!handleProtocolLine(line)) break
        }
    }

    private fun handleProtocolLine(line: Result<String?, DeviceError>): Boolean {
        val source = line.getOrElse { return true } ?: return false
        return handleProtocolPayload(source)
    }

    private fun handleProtocolPayload(source: String): Boolean {
        val request = parseJsonRequest(source) ?: return true
        val id = request.opt("id") as? String ?: return true
        return dispatchProtocolRequest(id, request.optString("operation"), request)
    }

    private fun parseJsonRequest(source: String): JSONObject? =
        try { JSONObject(source) } catch (_: JSONException) { null }

    private fun dispatchProtocolRequest(id: String, operation: String, request: JSONObject): Boolean {
        if (operation == "shutdown") return handleShutdownRequest(id)
        if (operation == "cancel") {
            cancelPendingCommand(id)
            return true
        }
        dispatchAsyncRequest(id, operation, request)
        return true
    }

    private fun handleShutdownRequest(id: String): Boolean {
        shutdownRequested = true
        send(JSONObject().put("id", id).put("ok", true).put("result", JSONObject()))
        return false
    }

    private fun cancelPendingCommand(id: String) {
        pendingCommands.remove(id)?.cancel()
    }

    private fun dispatchAsyncRequest(id: String, operation: String, request: JSONObject) {
        when (operation) {
            "preview" -> launchPreviewUpdate(id, request)
            "virtual-screen-policy" -> launchVirtualScreenPolicyUpdate(id, request)
            else -> launchCommand(id, operation, request)
        }
    }

    private fun launchPreviewUpdate(id: String, request: JSONObject) {
        val enabled = optBooleanArg(request, "enabled")
        scope.launch {
            sendReplyIfActive(isActive, id, lockedPreviewReply(enabled))
        }
    }

    private suspend fun lockedPreviewReply(enabled: Boolean): JSONObject =
        previewMutex.withLock { previewReply(enabled) }

    private fun sendReplyIfActive(active: Boolean, id: String, reply: JSONObject) {
        if (active) send(reply.put("id", id))
    }

    private fun launchVirtualScreenPolicyUpdate(id: String, request: JSONObject) {
        val alwaysOn = optBooleanArg(request, "alwaysOn")
        scope.launch {
            displays.setAlwaysOn(alwaysOn)
            if (isActive) send(JSONObject().put("id", id).put("ok", true).put("result", JSONObject()))
        }
    }

    private fun optBooleanArg(request: JSONObject, key: String): Boolean {
        val args = request.optJSONObject("args") ?: return false
        return args.optBoolean(key, false)
    }

    private fun launchCommand(id: String, operation: String, request: JSONObject) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val reply = commandMutex.withLock {
                    if (operation == "unlock-screen") unlockReply(request) else commandReply(request, operation)
                }
                if (isActive) send(reply.put("id", id))
            } finally {
                if (operation == "unlock-screen") request.remove("args")
                pendingCommands.remove(id, coroutineContext[Job])
            }
        }
        if (pendingCommands.putIfAbsent(id, job) != null) job.cancel() else job.start()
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

    private class ReconnectLoopState(var accepted: Boolean, var keepTrying: Boolean)

    private suspend fun acceptReconnection(): Boolean {
        val listener = reconnectListener ?: return false
        return acceptReconnectionWithListener(listener)
    }

    private suspend fun acceptReconnectionWithListener(listener: ServerSocket): Boolean {
        val secret = reconnectSecret ?: return false
        return acceptReconnectionLoop(listener, secret)
    }

    private suspend fun acceptReconnectionLoop(listener: ServerSocket, secret: String): Boolean {
        val state = ReconnectLoopState(false, true)
        while (shouldTryReconnect(state)) {
            acceptReconnectIteration(listener, secret, state)
        }
        return state.accepted
    }

    private fun shouldTryReconnect(state: ReconnectLoopState): Boolean =
        if (state.keepTrying) canContinueServing() else false

    private suspend fun acceptReconnectIteration(
        listener: ServerSocket,
        secret: String,
        state: ReconnectLoopState,
    ) {
        val client = acceptReconnectClient(listener)
        if (client == null) {
            state.keepTrying = false
            return
        }
        finishReconnectAttempt(client, secret, state)
    }

    private suspend fun finishReconnectAttempt(
        client: Socket,
        secret: String,
        state: ReconnectLoopState,
    ) {
        if (authenticateReconnectClient(client, secret)) {
            state.accepted = true
            state.keepTrying = false
        }
    }

    private suspend fun acceptReconnectClient(listener: ServerSocket): Socket? = try {
        runInterruptible(ioDispatcher) { listener.accept() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun authenticateReconnectClient(client: Socket, secret: String): Boolean {
        var accepted = false
        try {
            accepted = runReconnectAuthentication(client, secret)
        } finally {
            closeRejectedReconnectSocket(client, accepted)
        }
        return accepted
    }

    private suspend fun runReconnectAuthentication(client: Socket, secret: String): Boolean = try {
        client.soTimeout = 10_000
        attachIfAuthenticated(client, authenticateHelperApp(client, secret, ioDispatcher))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun attachIfAuthenticated(client: Socket, auth: Result<*, *>): Boolean {
        if (auth !is Result.Success) return false
        attachCallbackSocket(client)
        return true
    }

    private fun closeRejectedReconnectSocket(client: Socket, accepted: Boolean) {
        if (!accepted) closeQuietly("Close rejected reconnect socket.") { client.close() }
    }

    private fun signalPreviousHelper(pidFile: File, signal: Int) {
        captureResult("Signal previous helper.") {
            val pid = readPreviousHelperPid(pidFile)
            if (pid != null) killHelperIfRunning(pid, signal)
        }.handleFailure { }
    }

    private fun killHelperIfRunning(pid: Int, signal: Int) {
        if (isHelperProcess(pid)) Os.kill(pid, signal)
    }

    private fun readPreviousHelperPid(pidFile: File): Int? {
        if (!pidFile.exists()) return null
        return parseSignalablePid(pidFile.readText().trim())
    }

    private fun parseSignalablePid(rawPid: String): Int? {
        val pid = rawPid.toIntOrNull() ?: return null
        return signalablePidOrNull(pid)
    }

    private fun signalablePidOrNull(pid: Int): Int? =
        if (isSignalablePid(pid)) pid else null

    private fun isSignalablePid(pid: Int): Boolean =
        if (pid > 1) isOtherProcessPid(pid) else false

    private fun isOtherProcessPid(pid: Int): Boolean = pid != Process.myPid()

    private fun isHelperProcess(pid: Int): Boolean {
        val cmdlineFile = File("/proc/$pid/cmdline")
        return if (cmdlineFile.exists()) cmdlineFile.readText().contains("HiddenAppServer") else false
    }

    private fun releaseProcessLock() {
        val pidFile = processPidFile
        processPidFile = null
        if (pidFile != null) removeOwnPidFile(pidFile)
        releaseFileLock()
        closeLockFile()
    }

    private fun removeOwnPidFile(pidFile: File) {
        captureResult("Remove helper pid.") {
            if (pidFile.exists()) deletePidFileIfOwn(pidFile)
        }.handleFailure { }
    }

    private fun deletePidFileIfOwn(pidFile: File) {
        if (pidFile.readText().trim() == Process.myPid().toString()) {
            pidFile.delete()
        }
    }

    private fun releaseFileLock() {
        val lock = processLock ?: return
        processLock = null
        captureResult("Release lock.") { releaseValidFileLock(lock) }
    }

    private fun releaseValidFileLock(lock: FileLock) {
        if (lock.isValid) lock.release()
    }

    private fun closeLockFile() {
        val file = processLockFile ?: return
        processLockFile = null
        captureResult("Close lock file.") { file.close() }
    }

    private suspend fun previewReply(enabled: Boolean): JSONObject {
        if (!enabled) {
            displays.setPreviewSink(null)
            return JSONObject().put("ok", true).put("result", JSONObject())
        }
        return openPreviewReply()
    }

    private suspend fun openPreviewReply(): JSONObject =
        when (val result = providerGateway.openPreviewSession(previewProviderUri)) {
            is Result.Success -> {
                displays.setPreviewSink(result.value)
                JSONObject().put("ok", true).put("result", JSONObject())
            }
            is Result.Failure -> JSONObject()
                .put("ok", false)
                .put("error", JSONObject().put("code", result.error.code).put("message", result.error.message))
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
        val parsed = parseUnlockRequest(request) ?: return unlockFailure(UnlockPhase.Initialization)
        return executeUnlock(parsed.first, parsed.second)
    }

    private fun parseUnlockRequest(request: JSONObject): Pair<CredentialKind, CharArray>? {
        if (owners[request.optString("owner")] != DisplayPolicy.PhysicalAllowed) return null
        val arguments = request.remove("args") as? JSONObject ?: return null
        return parseUnlockArguments(arguments)
    }

    private fun parseUnlockArguments(arguments: JSONObject): Pair<CredentialKind, CharArray>? {
        val kind = findCredentialKind(arguments.opt("kind")) ?: return null
        val rawSecret = arguments.remove("secret") as? String ?: return null
        return kind to rawSecret.toCharArray()
    }

    private fun findCredentialKind(rawKind: Any?): CredentialKind? {
        for (entry in CredentialKind.entries) {
            if (entry.name == rawKind) return entry
        }
        return null
    }

    private suspend fun executeUnlock(kind: CredentialKind, secret: CharArray): JSONObject {
        try {
            if (!isValidCredentialSecret(kind, secret)) return unlockFailure(UnlockPhase.Initialization)
            return performScreenUnlock(kind, secret)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return unlockFailure(UnlockPhase.Initialization)
        } catch (_: LinkageError) {
            return unlockFailure(UnlockPhase.Initialization)
        } finally {
            secret.fill('\u0000')
        }
    }

    private suspend fun performScreenUnlock(kind: CredentialKind, secret: CharArray): JSONObject {
        val unlock = ScreenUnlock(AndroidKeyguard(context, shell, ioDispatcher), ioDispatcher)
        return when (val result = unlock.unlock(kind, secret)) {
            is Result.Success -> JSONObject().put("ok", true).put("result", JSONObject().put("unlocked", true))
            is Result.Failure -> unlockFailure(result.error)
        }
    }

    private fun isValidCredentialSecret(kind: CredentialKind, secret: CharArray): Boolean {
        val validator = credentialValidators[kind] ?: return false
        return validator(secret)
    }

    private fun isEmptySecret(secret: CharArray): Boolean = secret.isEmpty()

    private fun isValidPassword(secret: CharArray): Boolean =
        if (isValidCredentialLength(secret)) hasNoControlChars(secret) else false

    private fun hasNoControlChars(secret: CharArray): Boolean =
        scanValidPasswordChars(secret) == secret.size

    private fun scanValidPasswordChars(secret: CharArray): Int {
        var index = 0
        while (isValidPasswordCharAt(secret, index)) {
            index++
        }
        return index
    }

    private fun isValidPasswordCharAt(secret: CharArray, index: Int): Boolean =
        if (index < secret.size) isNonControlChar(secret[index]) else false

    private fun isNonControlChar(ch: Char): Boolean = !ch.isISOControl()

    private fun isValidPin(secret: CharArray): Boolean {
        if (!isValidCredentialLength(secret)) return false
        for (ch in secret) {
            if (!isAsciiDigit(ch)) return false
        }
        return true
    }

    private fun isValidCredentialLength(secret: CharArray): Boolean = secret.size in 4..64

    private fun isAsciiDigit(ch: Char): Boolean = ch in '0'..'9'

    private fun unlockFailure(phase: UnlockPhase): JSONObject = JSONObject().put("ok", false).put(
        "error",
        JSONObject()
            .put("code", "screen_unlock_failed")
            .put("stage", phase.wireName)
            .put("message", "Screen unlock was not confirmed. Replace the screen credential in Settings."),
    )

    private suspend fun execute(request: JSONObject): Result<JSONObject, DeviceError> {
        val operation = request.getString("operation")
        if (operation == "ping") return Result.Success(JSONObject())
        val owner = request.optString("owner")
        if (owner.isEmpty() || owner.length > 128) return Result.Failure(DeviceError("adb_failed", "Invalid hidden owner."))
        return executeForOwner(operation, owner, request.optJSONObject("args"))
    }

    private suspend fun executeForOwner(
        operation: String,
        owner: String,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> = when (operation) {
        "clear" -> {
            displays.releaseOwner(owner)
            Result.Success(JSONObject())
        }
        "bind-owner" -> bindOwner(owner, args)
        else -> executeRegisteredOwner(operation, owner, args)
    }

    private fun bindOwner(owner: String, args: JSONObject?): Result<JSONObject, DeviceError> {
        val policy = findDisplayPolicy(args)
            ?: return Result.Failure(DeviceError("adb_failed", "Invalid display policy."))
        return registerOwnerPolicy(owner, policy)
    }

    private fun registerOwnerPolicy(owner: String, policy: DisplayPolicy): Result<JSONObject, DeviceError> {
        val existing = owners.putIfAbsent(owner, policy)
        return if (existing == null) Result.Success(JSONObject()) else confirmOwnerPolicy(existing, policy)
    }

    private fun confirmOwnerPolicy(existing: DisplayPolicy, policy: DisplayPolicy): Result<JSONObject, DeviceError> =
        if (existing == policy) {
            Result.Success(JSONObject())
        } else {
            Result.Failure(DeviceError("policy_denied", "Owner policy cannot change."))
        }

    private fun buildDisplayPolicyMap(): Map<String, DisplayPolicy> {
        val map = HashMap<String, DisplayPolicy>()
        for (entry in DisplayPolicy.entries) {
            map[entry.name] = entry
        }
        return map
    }

    private fun findDisplayPolicy(args: JSONObject?): DisplayPolicy? {
        if (args == null) return null
        return displayPolicies[args.optString("policy")]
    }

    private suspend fun executeRegisteredOwner(
        operation: String,
        owner: String,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> {
        val policy = owners[owner] ?: return Result.Failure(DeviceError("invalid_owner", "Owner is not registered."))
        if (operation == "apps") return queryInstalledApps(args)
        return executeControlledOperation(operation, owner, policy, args)
    }

    private suspend fun executeControlledOperation(
        operation: String,
        owner: String,
        policy: DisplayPolicy,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> {
        val strict = policy == DisplayPolicy.VirtualOnly
        if (strict && isBlockedInVirtualOnly(operation, args)) {
            return Result.Failure(DeviceError("policy_denied", "Only virtual app actions are available."))
        }
        return executePolicyCheckedOperation(operation, owner, strict, args)
    }

    private fun isBlockedInVirtualOnly(operation: String, args: JSONObject?): Boolean =
        operation == "visible-launch" || isNonBackPress(operation, args)

    private fun isNonBackPress(operation: String, args: JSONObject?): Boolean =
        if (operation == "press") isNonBackAction(args) else false

    private fun isNonBackAction(args: JSONObject?): Boolean =
        optStringArg(args, "action") != "back"

    private suspend fun executePolicyCheckedOperation(
        operation: String,
        owner: String,
        strict: Boolean,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> =
        if (operation == "launch") {
            executeHiddenLaunch(owner, args)
        } else {
            executeNonHiddenLaunch(operation, owner, strict, args)
        }

    private suspend fun executeNonHiddenLaunch(
        operation: String,
        owner: String,
        strict: Boolean,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> =
        if (operation == "visible-launch") {
            executeVisibleLaunch(owner, args)
        } else {
            executeDisplayOrInput(operation, owner, strict, args)
        }

    private suspend fun queryInstalledApps(args: JSONObject?): Result<JSONObject, DeviceError> {
        val apps = installedApps.query(optStringArg(args, "query")).getOrElse { return Result.Failure(it) }
        val arr = JSONArray()
        for (app in apps) {
            arr.put(encodeInstalledApp(app))
        }
        return Result.Success(JSONObject().put("apps", arr))
    }

    private fun encodeInstalledApp(app: InstalledApp): JSONObject {
        val launchers = JSONArray()
        for (launcher in app.launchers) {
            launchers.put(JSONObject().put("name", launcher.name).put("component", launcher.component))
        }
        return JSONObject().put("name", app.name).put("package", app.packageName).put("launchers", launchers)
    }

    private fun optStringArg(args: JSONObject?, key: String): String =
        if (args == null) "" else stringOrEmpty(args.optString(key))

    private suspend fun executeHiddenLaunch(owner: String, args: JSONObject?): Result<JSONObject, DeviceError> {
        val spec = parseIntentSpec(args ?: JSONObject()).getOrElse { return Result.Failure(it) }
        return launchHiddenSpec(owner, spec)
    }

    private suspend fun launchHiddenSpec(owner: String, spec: IntentLaunchSpec): Result<JSONObject, DeviceError> {
        val launch = displays.launchChecked(owner, spec).getOrElse { return Result.Failure(it) }
        return Result.Success(
            JSONObject()
                .put("displayId", launch.geometry.displayId)
                .put("taskId", launch.taskId)
                .put("screenWidth", launch.geometry.screenWidth)
                .put("screenHeight", launch.geometry.screenHeight)
                .put("rotation", launch.geometry.rotation)
                .put("hidden", launch.hidden)
                .put("generation", launch.generation),
        )
    }

    private suspend fun executeVisibleLaunch(owner: String, args: JSONObject?): Result<JSONObject, DeviceError> {
        val spec = parseIntentSpec(args ?: JSONObject()).getOrElse { return Result.Failure(it.copy(code = "intent_failed")) }
        return startVisibleSpec(owner, spec)
    }

    private suspend fun startVisibleSpec(owner: String, spec: IntentLaunchSpec): Result<JSONObject, DeviceError> {
        val launch = HiddenIntents.build(context, spec).getOrElse { return Result.Failure(it.copy(code = "intent_failed")) }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        tasks.startVisibleActivity(launch).handleFailure { return Result.Failure(it) }
        displays.releaseOwner(owner)
        return Result.Success(JSONObject().put("performed", true))
    }

    private suspend fun executeDisplayOrInput(
        operation: String,
        owner: String,
        strict: Boolean,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> {
        val expectedGen = expectedGeneration(args)
        return if (operation == "display") {
            executeDisplayDescribe(owner, expectedGen, strict)
        } else {
            executeCaptureOrInput(operation, owner, expectedGen, strict, args)
        }
    }

    private suspend fun executeCaptureOrInput(
        operation: String,
        owner: String,
        expectedGen: Long?,
        strict: Boolean,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> =
        if (operation == "capture") {
            executeDisplayCapture(owner, expectedGen, strict)
        } else {
            executeInputOperation(operation, owner, expectedGen, strict, args)
        }

    private fun expectedGeneration(args: JSONObject?): Long? =
        if (args == null) null else readExpectedGeneration(args)

    private fun readExpectedGeneration(args: JSONObject): Long? =
        if (args.has("targetGeneration")) args.getLong("targetGeneration") else null

    private fun expectedGeometry(args: JSONObject?): HiddenDisplayGeometry? =
        if (args == null) null else readExpectedGeometry(args)

    private fun readExpectedGeometry(args: JSONObject): HiddenDisplayGeometry? =
        if (args.has("screenWidth")) {
            HiddenDisplayGeometry(0, args.getInt("rotation"), args.getInt("screenWidth"), args.getInt("screenHeight"))
        } else {
            null
        }

    private suspend fun executeDisplayDescribe(
        owner: String,
        expectedGen: Long?,
        strict: Boolean,
    ): Result<JSONObject, DeviceError> {
        val desc = displays.describeOwner(owner, expectedGen, strict).getOrElse { return Result.Failure(it) }
        val payload = JSONObject()
            .put("displayId", desc.geometry.displayId)
            .put("screenWidth", desc.geometry.screenWidth)
            .put("screenHeight", desc.geometry.screenHeight)
            .put("rotation", desc.geometry.rotation)
        putOptionalTaskId(payload, desc.taskId)
        return Result.Success(payload)
    }

    private fun putOptionalTaskId(payload: JSONObject, taskId: Int?) {
        if (taskId != null) payload.put("taskId", taskId)
    }

    private suspend fun executeDisplayCapture(
        owner: String,
        expectedGen: Long?,
        strict: Boolean,
    ): Result<JSONObject, DeviceError> {
        val cap = displays.capture(owner, expectedGen, strict).getOrElse { return Result.Failure(it) }
        return Result.Success(
            JSONObject()
                .put("displayId", cap.geometry.displayId)
                .put("screenWidth", cap.geometry.screenWidth)
                .put("screenHeight", cap.geometry.screenHeight)
                .put("rotation", cap.geometry.rotation)
                .put("width", cap.width)
                .put("height", cap.height)
                .put("png", cap.pngBase64),
        )
    }

    private suspend fun executeInputOperation(
        operation: String,
        owner: String,
        expectedGen: Long?,
        strict: Boolean,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> {
        val expectedGeom = expectedGeometry(args)
        val action = parseInputAction(operation, args).getOrElse { return Result.Failure(it) }
        input.perform(owner, expectedGen, strict, expectedGeom, action).handleFailure { return Result.Failure(it) }
        return Result.Success(JSONObject().put("performed", true))
    }

    private fun parseInputAction(operation: String, args: JSONObject?): Result<HiddenInputAction, DeviceError> {
        val parser = inputActionParsers[operation]
            ?: return Result.Failure(DeviceError("invalid_arguments", "Unsupported operation."))
        return parser(args)
    }

    private fun parseSwipeAction(args: JSONObject?): Result<HiddenInputAction, DeviceError> {
        val a = args ?: return Result.Failure(DeviceError("invalid_arguments", "Missing gesture arguments."))
        return Result.Success(
            HiddenInputAction.Swipe(
                a.getDouble("x").toFloat(),
                a.getDouble("y").toFloat(),
                a.getDouble("x2").toFloat(),
                a.getDouble("y2").toFloat(),
                a.getInt("durationMs"),
            ),
        )
    }

    private fun parsePressAction(args: JSONObject?): Result<HiddenInputAction, DeviceError> =
        Result.Success(HiddenInputAction.Press(optStringArg(args, "action")))

    private fun parseTypeAction(args: JSONObject?): Result<HiddenInputAction, DeviceError> {
        val a = args ?: return Result.Failure(DeviceError("invalid_arguments", "Missing type arguments."))
        return Result.Success(
            HiddenInputAction.TypeText(
                a.getString("inputOwner"),
                a.getString("inputLease"),
                a.getLong("inputDeadline"),
                a.getString("value"),
            ),
        )
    }

    private fun parseEditorAction(args: JSONObject?): Result<HiddenInputAction, DeviceError> {
        val a = args ?: return Result.Failure(DeviceError("invalid_arguments", "Missing editor-action arguments."))
        return Result.Success(
            HiddenInputAction.EditorAction(
                a.getString("inputOwner"),
                a.getString("inputLease"),
                a.getLong("inputDeadline"),
            ),
        )
    }

    private fun parseIntentSpec(args: JSONObject): Result<IntentLaunchSpec, DeviceError> =
        captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid intent arguments.") }) {
            IntentLaunchSpec(
                uri = optPresentString(args, "uri"),
                action = optPresentString(args, "action"),
                data = optPresentString(args, "data"),
                type = optPresentString(args, "type"),
                packageName = optPresentString(args, "package"),
                component = optPresentString(args, "component"),
                categories = parseIntentCategories(args.optJSONArray("categories")),
                extras = parseIntentExtras(args.optJSONObject("extras")),
            )
        }

    private fun optPresentString(args: JSONObject, key: String): String? =
        if (args.has(key) && !args.isNull(key)) args.optString(key) else null

    private fun parseIntentCategories(array: JSONArray?): List<String> =
        if (array == null) emptyList() else readIntentCategories(array)

    private fun readIntentCategories(array: JSONArray): List<String> =
        List(array.length()) { array.getString(it) }

    private fun parseIntentExtras(obj: JSONObject?): Map<String, IntentExtraValue> =
        if (obj == null) emptyMap() else readIntentExtras(obj)

    private fun readIntentExtras(obj: JSONObject): Map<String, IntentExtraValue> {
        val result = LinkedHashMap<String, IntentExtraValue>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            result[key] = parseIntentExtraValue(obj.get(key))
        }
        return result
    }

    private fun parseIntentExtraValue(value: Any): IntentExtraValue =
        if (value == JSONObject.NULL) IntentExtraValue.NullValue else parseNonNullExtraValue(value)

    private fun parseNonNullExtraValue(value: Any): IntentExtraValue {
        val parser = typedIntentExtraParsers[value.javaClass]
        return if (parser != null) parser(value) else parseNumericOrFallbackExtraValue(value)
    }

    private fun parseNumericOrFallbackExtraValue(value: Any): IntentExtraValue =
        if (value is Number) IntentExtraValue.DoubleValue(value.toDouble()) else IntentExtraValue.Text(value.toString())

    private fun nativeFailure(error: Throwable, fallback: String): DeviceError {
        val cause = unwrapInvocationTarget(error)
        val message = failureMessageOf(cause)
        val code = failureCodeOf(message, fallback)
        return DeviceError(code, message)
    }

    private fun unwrapInvocationTarget(error: Throwable): Throwable {
        var cause = error
        while (true) {
            cause = nextInvocationCause(cause) ?: return cause
        }
    }

    private fun nextInvocationCause(error: Throwable): Throwable? =
        if (error is InvocationTargetException) error.cause else null

    private fun failureMessageOf(cause: Throwable): String =
        cause.message ?: cause.toString()

    private fun failureCodeOf(message: String, fallback: String): String =
        if (message.matches(ERROR_CODE_PATTERN)) message else fallback

    private fun send(message: JSONObject) {
        synchronized(writeLock) {
            if (reconnectListener != null && callback?.isClosed != false) return
            output.println(message)
            output.flush()
        }
    }

    companion object {
        private val CALLBACK_SECRET_PATTERN = Regex("[0-9a-f]{64}")
        private val ERROR_CODE_PATTERN = Regex("[a-z_]+")
        private val STALE_HELPER_SIGNALS = mapOf(
            500L to OsConstants.SIGTERM,
            2_500L to OsConstants.SIGKILL,
        )

        @JvmStatic
        fun main(args: Array<String>) = HiddenAppServer().run(args)
    }
}
