package com.zoffl.android.bot.service.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenAppProcessLock
import com.zoffl.android.bot.gateway.device.HiddenAppSocketTransport
import com.zoffl.android.bot.gateway.device.HiddenProtocolEvent
import com.zoffl.android.bot.gateway.device.HiddenProtocolReply
import com.zoffl.android.bot.gateway.device.HiddenProtocolRequest
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.deviceErrorFromThrowable
import com.zoffl.android.bot.stateful.device.HiddenAppOwners
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.stateful.device.HiddenPreviewSession
import com.zoffl.android.bot.stateful.device.HiddenPreviewStatus
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class HiddenServiceStartOutcome {
    ReadyToServe,
    RecoveryCompleted,
}

class HiddenAppService(
    private val dispatchers: AppDispatchers,
    private val owners: HiddenAppOwners,
    private val processLock: HiddenAppProcessLock,
    private val transport: HiddenAppSocketTransport,
    private val tasks: HiddenTasks,
    private val displays: HiddenDisplaySession,
    private val preview: HiddenPreviewSession,
    private val textInput: HiddenTextInputController,
    private val commandExecutor: HiddenAppCommandExecutor,
    private val unlockHandler: HiddenAppUnlockHandler,
) {
    private sealed interface StartupMode {
        data class Stdio(val appPackage: String?) : StartupMode
        data class Recover(val appPackage: String) : StartupMode
        data class Callback(val appPackage: String, val port: Int, val secret: String) : StartupMode
    }

    private class ConnectionSession(
        val scope: CoroutineScope,
        val inFlight: ConcurrentHashMap<String, Job> = ConcurrentHashMap(),
    )

    private data class ServeStep(
        val exitCode: Int,
        val keepServing: Boolean,
    )

    private val serverScope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val commandMutex = Mutex()
    private val activeConnection = AtomicReference<ConnectionSession?>(null)
    private val shutdownRequested = AtomicBoolean(false)
    private val appPackage = AtomicReference("")

    suspend fun start(args: Array<String>): Result<HiddenServiceStartOutcome, DeviceError> {
        val mode = parseStartupMode(args).getOrElse { return Result.Failure(it) }
        attachTransportForMode(mode).handleFailure { return Result.Failure(it) }
        val initialized = runInitialization(mode)
        if (initialized is Result.Failure) {
            cleanupFailedStart(initialized.error)
        }
        return initialized
    }

    suspend fun serveAndShutdown(): Int {
        return try {
            serveConnections()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log { error.message ?: "Hidden app service failed." }
            1
        } finally {
            withContext(NonCancellable) {
                shutdownResources()
            }
        }
    }

    private fun parseStartupMode(args: Array<String>): Result<StartupMode, DeviceError> {
        if (args.getOrNull(1) == "--callback") return parseCallbackMode(args)
        val pkg = args.firstOrNull()
        if (pkg != null && args.getOrNull(1) == "--recover") return Result.Success(StartupMode.Recover(pkg))
        return Result.Success(StartupMode.Stdio(pkg))
    }

    private fun parseCallbackMode(args: Array<String>): Result<StartupMode, DeviceError> {
        val port = if (args.size == 4) args[2].toIntOrNull() else null
        return if (port != null) Result.Success(StartupMode.Callback(args[0], port, args[3]))
        else Result.Failure(DeviceError("invalid_arguments", "Invalid Android debugging callback."))
    }

    private suspend fun attachTransportForMode(mode: StartupMode): Result<Unit, DeviceError> = when (mode) {
        is StartupMode.Callback -> transport.connectCallback(mode.port, mode.secret)
        is StartupMode.Stdio, is StartupMode.Recover -> {
            transport.openStdio()
            Result.Success(Unit)
        }
    }

    private suspend fun runInitialization(mode: StartupMode): Result<HiddenServiceStartOutcome, DeviceError> = try {
        initialize(mode)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(deviceErrorFromThrowable(error, "adb_failed"))
    } catch (error: LinkageError) {
        Result.Failure(deviceErrorFromThrowable(error, "adb_failed"))
    }

    private suspend fun initialize(mode: StartupMode): Result<HiddenServiceStartOutcome, DeviceError> {
        val pkg = resolveAppPackage(mode)
            ?: return Result.Failure(DeviceError("invalid_arguments", "Missing app package."))
        appPackage.set(pkg)
        val isCallback = mode is StartupMode.Callback
        processLock.acquire(isCallback).handleFailure { return Result.Failure(it) }
        tasks.initialize().handleFailure { return Result.Failure(it) }
        textInput.recoverInput(pkg).handleFailure { return Result.Failure(it) }
        if (mode is StartupMode.Recover) {
            withContext(NonCancellable) { processLock.release() }
            return Result.Success(HiddenServiceStartOutcome.RecoveryCompleted)
        }
        return finishStartup(isCallback)
    }

    private fun resolveAppPackage(mode: StartupMode): String? = when (mode) {
        is StartupMode.Stdio -> mode.appPackage
        is StartupMode.Recover -> mode.appPackage
        is StartupMode.Callback -> mode.appPackage
    }

    private suspend fun finishStartup(callbackMode: Boolean): Result<HiddenServiceStartOutcome, DeviceError> {
        tasks.listRunningTasks().handleFailure { return Result.Failure(it) }
        if (callbackMode) {
            transport.openReconnectListener().handleFailure { return Result.Failure(it) }
        }
        transport.sendReady()
        serverScope.launch { monitorDisplays() }
        return Result.Success(HiddenServiceStartOutcome.ReadyToServe)
    }

    private suspend fun cleanupFailedStart(error: DeviceError) = withContext(NonCancellable) {
        runSafely("Report startup failure.") { transport.sendEvent(HiddenProtocolEvent.Failed(error.message)) }
        runSafely("Close active connection.") { transport.closeActiveConnection() }
        runSafely("Close reconnect listener.") { transport.closeReconnectListener() }
        runSafely("Release process lock.") { processLock.release() }
        serverScope.cancel()
    }

    private suspend fun monitorDisplays() {
        runSafely("Display monitor failed.") {
            while (currentCoroutineContext().isActive) {
                delay(200.milliseconds)
                displays.pollDisplayTasks()
            }
        }
    }

    private suspend fun serveConnections(): Int {
        var state = ServeStep(exitCode = 0, keepServing = true)
        while (shouldContinueLoop(state)) {
            state = stepNextConnection(state.exitCode)
        }
        return state.exitCode
    }

    private fun shouldContinueLoop(state: ServeStep): Boolean =
        state.keepServing and canContinueServing()

    private suspend fun stepNextConnection(previousExitCode: Int): ServeStep {
        val exitCode = resolveIterationExitCode(previousExitCode, serveCurrentConnection())
        resetClientConnection()
        return applyNextConnectionResult(exitCode, prepareNextConnection())
    }

    private fun resolveIterationExitCode(previousExitCode: Int, iterationExit: Int): Int =
        if (iterationExit != 0) iterationExit else previousExitCode

    private suspend fun applyNextConnectionResult(
        exitCode: Int,
        next: Result<Boolean, DeviceError>,
    ): ServeStep = when (next) {
        is Result.Success -> applyReconnectionOutcome(exitCode, next.value)
        is Result.Failure -> {
            log { "${next.error.code}: ${next.error.message}" }
            ServeStep(exitCode = 1, keepServing = false)
        }
    }

    private suspend fun applyReconnectionOutcome(exitCode: Int, reconnected: Boolean): ServeStep {
        if (!reconnected) return ServeStep(exitCode = exitCode, keepServing = false)
        transport.sendReady()
        return ServeStep(exitCode = 0, keepServing = true)
    }

    private suspend fun serveCurrentConnection(): Int {
        val connection = startConnectionSession()
        while (canContinueServing()) {
            val request = transport.readRequest().getOrElse { error ->
                log { "${error.code}: ${error.message}" }
                return 1
            } ?: return 0
            dispatchRequest(connection, request)
        }
        return 0
    }

    private fun startConnectionSession(): ConnectionSession {
        val scope = CoroutineScope(SupervisorJob(serverScope.coroutineContext[Job]) + dispatchers.io)
        val connection = ConnectionSession(scope)
        activeConnection.set(connection)
        launchConnectionObservers(scope)
        return connection
    }

    private fun launchConnectionObservers(scope: CoroutineScope) {
        scope.launch {
            runSafely("Takeover observer failed.") {
                displays.takeovers.collect { event ->
                    if (canSendOn(scope)) {
                        transport.sendEvent(HiddenProtocolEvent.Takeover(event.owner, event.generation))
                    }
                }
            }
        }
        scope.launch {
            runSafely("Preview observer failed.") {
                preview.state.collect { status ->
                    val event = previewEvent(status)
                    if (event != null && canSendOn(scope)) {
                        transport.sendEvent(event)
                    }
                }
            }
        }
    }

    private fun previewEvent(preview: HiddenPreviewStatus): HiddenProtocolEvent? = when (preview) {
        HiddenPreviewStatus.Inactive -> HiddenProtocolEvent.PreviewInactive
        is HiddenPreviewStatus.Active -> HiddenProtocolEvent.PreviewActive(preview.width, preview.height)
        HiddenPreviewStatus.Disabled, HiddenPreviewStatus.Closed -> null
    }

    private suspend fun dispatchRequest(connection: ConnectionSession, request: HiddenProtocolRequest) = when (request) {
        is HiddenProtocolRequest.Shutdown -> handleShutdownRequest(request.id)
        is HiddenProtocolRequest.UnlockScreen -> launchSerialized(connection, request.id, "Unlock command failed.", { request.secret?.fill('\u0000') }) {
            unlockHandler.handle(request)
        }
        is HiddenProtocolRequest.Command -> launchSerialized(connection, request.id, "Command execution failed.") {
            commandExecutor.execute(request, appPackage.get())
        }
        else -> dispatchControlRequest(connection, request)
    }

    private fun dispatchControlRequest(connection: ConnectionSession, request: HiddenProtocolRequest) = when (request) {
        is HiddenProtocolRequest.Cancel -> cancelInFlight(connection, request.id)
        is HiddenProtocolRequest.Preview -> launchPreviewUpdate(connection.scope, request.id, request.enabled)
        is HiddenProtocolRequest.VirtualScreenPolicy -> launchVirtualScreenPolicyUpdate(connection.scope, request.id, request.alwaysOn)
        else -> Unit
    }

    private fun cancelInFlight(connection: ConnectionSession, id: String) {
        connection.inFlight.remove(id)?.cancel()
    }

    private suspend fun handleShutdownRequest(id: String) {
        shutdownRequested.set(true)
        runSafely("Close reconnect listener.") { transport.closeReconnectListener() }
        runSafely("Cancel connection handlers.") { cancelAndJoinConnectionScope() }
        runSafely("Disable preview.") { disablePreview() }
        runSafely("Recover input.") { recoverInputSafely() }
        runSafely("Destroy virtual display.") { displays.destroyVirtualDisplay() }
        transport.sendReply(HiddenProtocolReply.SuccessEmpty(id))
    }

    private fun launchPreviewUpdate(scope: CoroutineScope, id: String, enabled: Boolean) {
        scope.launch {
            runSafely("Preview update failed.") {
                if (!canSendOn(scope)) return@runSafely
                val reply = applyPreviewUpdate(id, enabled)
                if (canSendOn(scope)) transport.sendReply(reply)
            }
        }
    }

    private suspend fun applyPreviewUpdate(id: String, enabled: Boolean): HiddenProtocolReply =
        when (val result = preview.setEnabled(enabled, appPackage.get())) {
            is Result.Success -> HiddenProtocolReply.SuccessEmpty(id)
            is Result.Failure -> HiddenProtocolReply.Failure(id, result.error)
        }

    private fun launchVirtualScreenPolicyUpdate(scope: CoroutineScope, id: String, alwaysOn: Boolean) {
        scope.launch {
            runSafely("Virtual screen policy failed.") {
                if (!canSendOn(scope)) return@runSafely
                displays.setAlwaysOn(alwaysOn)
                if (canSendOn(scope)) transport.sendReply(HiddenProtocolReply.SuccessEmpty(id))
            }
        }
    }

    private fun launchSerialized(
        connection: ConnectionSession,
        id: String,
        failureMessage: String,
        onCleanup: () -> Unit = {},
        execute: suspend () -> HiddenProtocolReply,
    ) {
        val scope = connection.scope
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                runSafely(failureMessage) {
                    val reply = commandMutex.withLock {
                        if (!canSendOn(scope)) return@withLock null
                        execute()
                    }
                    if (reply != null && canSendOn(scope)) transport.sendReply(reply)
                }
            } finally {
                onCleanup()
                connection.inFlight.remove(id, coroutineContext[Job])
            }
        }
        if (connection.inFlight.putIfAbsent(id, job) != null) {
            onCleanup()
            job.cancel()
        } else {
            job.start()
        }
    }

    private suspend fun prepareNextConnection(): Result<Boolean, DeviceError> {
        if (!canReconnect()) return Result.Success(false)
        displays.releaseCurrentOwner()
        return transport.acceptReconnection()
    }

    private fun canReconnect(): Boolean =
        !shutdownRequested.get() && hasAlwaysOnReconnectListener()

    private fun hasAlwaysOnReconnectListener(): Boolean =
        displays.state.value.alwaysOn && transport.hasReconnectListener()

    private suspend fun resetClientConnection() {
        runSafely("Await connection handlers.") { cancelAndJoinConnectionScope() }
        runSafely("Disable preview.") { disablePreview() }
        owners.clear()
        runSafely("Recover input.") { recoverInputSafely() }
        runSafely("Close active connection.") { transport.closeActiveConnection() }
    }

    private suspend fun shutdownResources() {
        runSafely("Reset client connection.") { resetClientConnection() }
        runSafely("Close reconnect listener.") { transport.closeReconnectListener() }
        runSafely("Close preview.") { preview.close() }
        runSafely("Close displays.") { displays.close() }
        runSafely("Release process lock.") { processLock.release() }
        serverScope.cancel()
    }

    private suspend fun cancelAndJoinConnectionScope() {
        val connection = activeConnection.getAndSet(null) ?: return
        val job = connection.scope.coroutineContext[Job]
        connection.inFlight.values.forEach { it.cancel() }
        connection.inFlight.clear()
        job?.cancel()
        job?.join()
    }

    private suspend fun disablePreview() {
        val pkg = appPackage.get()
        if (pkg.isNotEmpty()) {
            preview.setEnabled(false, pkg).handleFailure { log { "${it.code}: ${it.message}" } }
        }
    }

    private suspend fun recoverInputSafely() {
        val pkg = appPackage.get()
        if (pkg.isNotEmpty()) {
            textInput.recoverInput(pkg).handleFailure { log { "${it.code}: ${it.message}" } }
        }
    }

    private fun canContinueServing(): Boolean = serverScope.isActive && !shutdownRequested.get()

    private fun canSendOn(scope: CoroutineScope): Boolean = scope.isActive && !shutdownRequested.get()

    private suspend fun runSafely(failureMessage: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log { error.message ?: failureMessage }
        }
    }
}
