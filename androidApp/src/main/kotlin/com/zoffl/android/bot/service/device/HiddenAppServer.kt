package com.zoffl.android.bot.service.device

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.net.toUri
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenDisplayController
import com.zoffl.android.bot.gateway.device.HiddenInputController
import com.zoffl.android.bot.gateway.device.HiddenInputProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenPreviewEvent
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.InstalledApps
import com.zoffl.android.bot.gateway.device.readBoundedLine
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.ioDispatcher
import com.zoffl.android.bot.util.log
import java.io.BufferedReader
import java.util.concurrent.ConcurrentHashMap
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException
import org.json.JSONObject

@SuppressLint("PrivateApi")
class HiddenAppServer(
    private val ioDispatcher: CoroutineDispatcher,
    private val imeClassName: String = "com.zoffl.android.bot.AdbInputMethod",
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val commandMutex = Mutex()
    private val previewMutex = Mutex()
    private val owners = ConcurrentHashMap<String, DisplayPolicy>()
    private val pendingCommands = ConcurrentHashMap<String, Job>()
    private val processLock = HiddenAppProcessLock(ioDispatcher)
    private val transport = HiddenAppSocketTransport(ioDispatcher)

    private lateinit var shell: HiddenShell
    private lateinit var tasks: HiddenTasks
    private lateinit var displays: HiddenDisplayController
    private lateinit var input: HiddenInputController
    private lateinit var previewProviderUri: Uri
    private lateinit var providerGateway: HiddenInputProviderGateway
    private lateinit var context: Context
    private lateinit var commandExecutor: HiddenAppCommandExecutor

    @Volatile private var shutdownRequested = false

    private class ConnectionLoopState(var exitCode: Int, var keepServing: Boolean)

    private fun run(args: Array<String>) {
        val started = try {
            runBlocking { startWithArgs(args) }
        } catch (error: Exception) {
            Result.Failure(nativeHiddenDeviceFailure(error, "adb_failed"))
        } catch (error: LinkageError) {
            Result.Failure(nativeHiddenDeviceFailure(error, "adb_failed"))
        }
        when (started) {
            is Result.Success -> finishStartup(started.value)
            is Result.Failure -> {
                transport.send(JSONObject().put("event", "failed").put("message", started.error.message))
                processLock.release()
                exitProcess(1)
            }
        }
    }

    private fun finishStartup(keepRunning: Boolean) {
        if (keepRunning) {
            Looper.loop()
        } else {
            processLock.release()
            exitProcess(0)
        }
    }

    private suspend fun startWithArgs(args: Array<String>): Result<Boolean, DeviceError> {
        connectIfCallback(args)
        return initialize(args)
    }

    private suspend fun connectIfCallback(args: Array<String>) {
        if (!isCallbackMode(args)) return
        transport.connectCallback(args).handleFailure { exitProcess(1) }
    }

    private suspend fun initialize(args: Array<String>): Result<Boolean, DeviceError> {
        if (args.isEmpty()) return Result.Failure(DeviceError("invalid_arguments", "Missing app package."))
        processLock.acquire(isCallbackMode(args)).handleFailure { return Result.Failure(it) }
        return initializeRuntime(args)
    }

    private fun isCallbackMode(args: Array<String>): Boolean = args.getOrNull(1) == "--callback"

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
        val installedApps = InstalledApps(context, ioDispatcher)
        val inputMethod = ComponentName(packageName, imeClassName).flattenToShortString()
        val inputProviderUri = "content://$packageName.adb-input".toUri()
        previewProviderUri = "content://$packageName.preview-frame".toUri()
        providerGateway = HiddenInputProviderGateway(ioDispatcher)
        displays = HiddenDisplayController(context, tasks, mainHandler, inputMethod, shell, ioDispatcher)
        input = HiddenInputController(context, tasks, displays, shell, providerGateway, inputMethod, inputProviderUri, ioDispatcher)
        commandExecutor = HiddenAppCommandExecutor(context, tasks, displays, input, installedApps, owners)
        return input.recoverInput()
    }

    private suspend fun finishInitialization(args: Array<String>): Result<Boolean, DeviceError> {
        if (args.getOrNull(1) == "--recover") return Result.Success(false)
        tasks.tasks().handleFailure { return Result.Failure(it) }
        startDisplayObservers()
        if (isCallbackMode(args)) transport.openReconnectListener()
        transport.send(transport.readyEvent())
        scope.launch { runConnectionLoop() }
        return Result.Success(true)
    }

    private fun startDisplayObservers() {
        scope.launch {
            displays.takeovers.collect { event ->
                transport.send(JSONObject().put("event", "takeover").put("owner", event.owner).put("generation", event.generation))
            }
        }
        scope.launch {
            displays.previewEvents.collect { event ->
                transport.send(previewEventMessage(event))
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

    private suspend fun serveConnections(): Int {
        val state = ConnectionLoopState(0, true)
        while (shouldServeConnection(state)) {
            serveConnectionIteration(state)
        }
        return state.exitCode
    }

    private fun shouldServeConnection(state: ConnectionLoopState): Boolean =
        state.keepServing && canContinueServing()

    private suspend fun serveConnectionIteration(state: ConnectionLoopState) {
        state.exitCode = mergeExitCode(state.exitCode, serveCurrentConnection())
        resetClientConnection()
        if (prepareNextConnection()) {
            state.exitCode = 0
            transport.send(transport.readyEvent())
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
        return transport.acceptReconnection()
    }

    private fun canReconnect(): Boolean =
        !shutdownRequested && hasAlwaysOnReconnectListener()

    private fun hasAlwaysOnReconnectListener(): Boolean =
        displays.isAlwaysOn() && transport.hasReconnectListener()

    private suspend fun shutdownServer(exitCode: Int) {
        resetClientConnection()
        transport.closeReconnectListener()
        captureResult("Close displays.") { displays.close() }.handleFailure { }
        processLock.release()
        scope.cancel()
        exitProcess(exitCode)
    }

    private suspend fun serveCurrentConnection(): Int = try {
        transport.openReader().use { reader ->
            processProtocolLines(reader)
        }
        0
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        log { error.message ?: "Hidden protocol failed." }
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

    private suspend fun handleProtocolLine(line: Result<String?, DeviceError>): Boolean {
        val source = line.getOrElse { return true } ?: return false
        return handleProtocolPayload(source)
    }

    private suspend fun handleProtocolPayload(source: String): Boolean {
        val request = parseJsonRequest(source) ?: return true
        val id = request.opt("id") as? String ?: return true
        return dispatchProtocolRequest(id, request.optString("operation"), request)
    }

    private fun parseJsonRequest(source: String): JSONObject? =
        try { JSONObject(source) } catch (_: JSONException) { null }

    private suspend fun dispatchProtocolRequest(id: String, operation: String, request: JSONObject): Boolean {
        if (operation == "shutdown") return handleShutdownRequest(id)
        if (operation == "cancel") {
            cancelPendingCommand(id)
            return true
        }
        dispatchAsyncRequest(id, operation, request)
        return true
    }

    private suspend fun handleShutdownRequest(id: String): Boolean {
        shutdownRequested = true
        transport.closeReconnectListener()
        captureResult("Destroy displays.") { displays.destroyPool() }.handleFailure { }
        transport.send(JSONObject().put("id", id).put("ok", true).put("result", JSONObject()))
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
        if (active) transport.send(reply.put("id", id))
    }

    private fun launchVirtualScreenPolicyUpdate(id: String, request: JSONObject) {
        val alwaysOn = optBooleanArg(request, "alwaysOn")
        scope.launch {
            displays.setAlwaysOn(alwaysOn)
            if (isActive) transport.send(JSONObject().put("id", id).put("ok", true).put("result", JSONObject()))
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
                    if (operation == "unlock-screen") {
                        handleHiddenScreenUnlock(request, owners, context, shell, ioDispatcher)
                    } else {
                        commandExecutor.commandReply(request, operation)
                    }
                }
                if (isActive) transport.send(reply.put("id", id))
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
        captureResult("Recover input.") { input.recoverInput().handleFailure { log { "${it.code}: ${it.message}" } } }
        transport.closeCallback()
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

    companion object {
        @JvmStatic
        fun main(args: Array<String>) = HiddenAppServer(ioDispatcher()).run(args)
    }
}
