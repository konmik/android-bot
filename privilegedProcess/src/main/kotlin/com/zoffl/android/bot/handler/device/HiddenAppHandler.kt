package com.zoffl.android.bot.handler.device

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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class HiddenAppHandler(
    private val dispatchers: AppDispatchers,
    private val owners: HiddenAppOwners,
    private val processLock: HiddenAppProcessLock,
    private val transport: HiddenAppSocketTransport,
    private val tasks: HiddenTasks,
    private val displays: HiddenDisplaySession,
    private val preview: HiddenPreviewSession,
    private val textInput: HiddenTextInputHandler,
    private val commandHandler: HiddenAppCommandHandler,
    private val unlockHandler: HiddenAppUnlockHandler,
) {
    private enum class ReconnectResult {
        Reconnected,
        Stop,
        Failed,
    }

    private class ConnectionSession(
        val scope: CoroutineScope,
        val cancellations: MutableSharedFlow<String> = MutableSharedFlow(extraBufferCapacity = 64),
        val activeIdsMutex: Mutex = Mutex(),
        val activeIds: MutableSet<String> = mutableSetOf(),
        val controlMutex: Mutex = Mutex(),
    )

    private val serverScope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val commandMutex = Mutex()
    private val activeConnection = AtomicReference<ConnectionSession?>(null)
    private val shutdownRequested = AtomicBoolean(false)
    private val cleanedUp = AtomicBoolean(false)
    private val appPackage = AtomicReference<String?>(null)

    suspend fun startStdio(pkg: String): Result<Unit, DeviceError> {
        transport.openStdio()
        return runGuardedStartup {
            appPackage.set(pkg)
            processLock.acquire(replaceExisting = false).handleFailure { return@runGuardedStartup Result.Failure(it) }
            prepareRuntime(pkg).handleFailure { return@runGuardedStartup Result.Failure(it) }
            activateReadySession()
        }
    }

    suspend fun startCallback(pkg: String, port: Int, secret: String): Result<Unit, DeviceError> {
        transport.connectCallback(port, secret).handleFailure { return Result.Failure(it) }
        return runGuardedStartup {
            appPackage.set(pkg)
            processLock.acquire(replaceExisting = true).handleFailure { return@runGuardedStartup Result.Failure(it) }
            prepareRuntime(pkg).handleFailure { return@runGuardedStartup Result.Failure(it) }
            transport.openReconnectListener().handleFailure { return@runGuardedStartup Result.Failure(it) }
            activateReadySession()
        }
    }

    suspend fun serveAndShutdown(): Int = try {
        coroutineScope {
            val monitorJob = launch { monitorDisplays() }
            try {
                serveConnections()
            } finally {
                monitorJob.cancel()
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        log { error.message ?: "Hidden app handler failed." }
        1
    } finally {
        withContext(NonCancellable) { shutdownResources() }
    }

    private suspend fun runGuardedStartup(
        block: suspend () -> Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> {
        var outcome: Result<Unit, DeviceError>? = null
        return try {
            captureStartupFailure(block).also { outcome = it }
        } finally {
            cleanupIfStartupIncomplete(outcome)
        }
    }

    private suspend fun cleanupIfStartupIncomplete(outcome: Result<Unit, DeviceError>?) {
        if (outcome is Result.Success) return
        cleanupFailedStart(startupFailureError(outcome))
    }

    private fun startupFailureError(outcome: Result<Unit, DeviceError>?): DeviceError? =
        (outcome as? Result.Failure)?.error

    private suspend fun captureStartupFailure(
        block: suspend () -> Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(deviceErrorFromThrowable(error, "adb_failed"))
    } catch (error: LinkageError) {
        Result.Failure(deviceErrorFromThrowable(error, "adb_failed"))
    }

    private suspend fun prepareRuntime(pkg: String): Result<Unit, DeviceError> {
        tasks.initialize().handleFailure { return Result.Failure(it) }
        textInput.recoverInputMethod(pkg).handleFailure { return Result.Failure(it) }
        return tasks.listRunningTasks().let { result ->
            when (result) {
                is Result.Success -> Result.Success(Unit)
                is Result.Failure -> result
            }
        }
    }

    private suspend fun activateReadySession(): Result<Unit, DeviceError> {
        startConnectionSession()
        transport.sendReady()
        return Result.Success(Unit)
    }

    private suspend fun cleanupFailedStart(error: DeviceError?) = withContext(NonCancellable) {
        if (error != null) runLogged("Report startup failure.") { transport.sendEvent(HiddenProtocolEvent.Failed(error.message)) }
        runLogged("Cancel connection handlers.") { cancelAndJoinConnectionScope() }
        runLogged("Close active connection.") { transport.closeActiveConnection() }
        runLogged("Close reconnect listener.") { transport.closeReconnectListener() }
        runLogged("Release process lock.") { processLock.release() }
        serverScope.cancel()
    }

    private suspend fun monitorDisplays() = runLogged("Display monitor failed.") {
        while (currentCoroutineContext().isActive && canContinueServing()) {
            delay(200.milliseconds)
            displays.reconcileDisplayTasks()
        }
    }

    private suspend fun serveConnections(): Int {
        var exitCode = 0
        while (canContinueServing()) {
            val iterationExit = serveCurrentConnection()
            if (iterationExit != 0) exitCode = iterationExit
            val next = tryReconnectNextClient()
            if (next == ReconnectResult.Stop) break
            if (next == ReconnectResult.Failed) return 1
        }
        return exitCode
    }

    private suspend fun tryReconnectNextClient(): ReconnectResult {
        if (!canReconnect()) return ReconnectResult.Stop
        resetClientConnection()
        return when (val next = transport.acceptReconnection()) {
            is Result.Failure -> {
                log { "${next.error.code}: ${next.error.message}" }
                ReconnectResult.Failed
            }
            is Result.Success -> activateReconnection(next.value)
        }
    }

    private suspend fun activateReconnection(reconnected: Boolean): ReconnectResult {
        if (!reconnected) return ReconnectResult.Stop
        startConnectionSession()
        transport.sendReady()
        return ReconnectResult.Reconnected
    }

    private suspend fun serveCurrentConnection(): Int {
        val connection = activeConnection.get() ?: startConnectionSession()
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
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runLogged("Takeover observer failed.") {
                displays.takeovers.collect { event ->
                    if (canSendOn(scope)) transport.sendEvent(HiddenProtocolEvent.Takeover(event.owner, event.generation))
                }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runLogged("Preview observer failed.") {
                preview.state.collect { status ->
                    val event = previewEvent(status)
                    if (event != null && canSendOn(scope)) transport.sendEvent(event)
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
        is HiddenProtocolRequest.UnlockScreen -> launchCommandRequest(connection, request.id, "Unlock command failed.") {
            unlockHandler.unlockScreen(request)
        }
        is HiddenProtocolRequest.Command -> launchCommandRequest(connection, request.id, "Command execution failed.") {
            withAppPackage(request.id) { commandHandler.execute(request, it) }
        }
        else -> dispatchControlRequest(connection, request)
    }

    private suspend fun dispatchControlRequest(connection: ConnectionSession, request: HiddenProtocolRequest) = when (request) {
        is HiddenProtocolRequest.Cancel -> connection.cancellations.tryEmit(request.id)
        is HiddenProtocolRequest.Preview -> launchControlRequest(connection, request.id, "Preview update failed.") {
            withAppPackage(request.id) { applyPreviewUpdate(request.id, request.enabled, it) }
        }
        is HiddenProtocolRequest.VirtualScreenPolicy ->
            launchControlRequest(connection, request.id, "Virtual screen policy failed.") {
                displays.setAlwaysOn(request.alwaysOn)
                HiddenProtocolReply.SuccessEmpty(request.id)
            }
        else -> Unit
    }

    private suspend fun handleShutdownRequest(id: String) {
        shutdownRequested.set(true)
        if (cleanedUp.compareAndSet(false, true)) performFullShutdownCleanup()
        runLogged("Send shutdown reply.") { transport.sendReply(HiddenProtocolReply.SuccessEmpty(id)) }
    }

    private suspend fun withAppPackage(id: String, block: suspend (String) -> HiddenProtocolReply): HiddenProtocolReply {
        val pkg = appPackage.get()
            ?: return HiddenProtocolReply.Failure(id, DeviceError("invalid_arguments", "Missing app package."))
        return block(pkg)
    }

    private suspend fun applyPreviewUpdate(id: String, enabled: Boolean, pkg: String): HiddenProtocolReply =
        when (val result = preview.setEnabled(enabled, pkg)) {
            is Result.Success -> HiddenProtocolReply.SuccessEmpty(id)
            is Result.Failure -> HiddenProtocolReply.Failure(id, result.error)
        }

    private suspend fun launchCommandRequest(
        connection: ConnectionSession,
        id: String,
        failureMessage: String,
        execute: suspend () -> HiddenProtocolReply,
    ) = launchTrackedRequest(connection, id, failureMessage) {
        raceWithCancellation(connection, id) {
            commandMutex.withLock { executeGuardedReply(connection.scope, id, failureMessage, execute) }
        }
    }

    private suspend fun launchControlRequest(
        connection: ConnectionSession,
        id: String,
        failureMessage: String,
        execute: suspend () -> HiddenProtocolReply,
    ) = launchTrackedRequest(connection, id, failureMessage) {
        connection.controlMutex.withLock { executeGuardedReply(connection.scope, id, failureMessage, execute) }
    }

    private suspend fun launchTrackedRequest(
        connection: ConnectionSession,
        id: String,
        failureMessage: String,
        produceReply: suspend () -> HiddenProtocolReply?,
    ) {
        if (!connection.activeIdsMutex.withLock { connection.activeIds.add(id) }) {
            sendDuplicateRequestFailure(connection.scope, id)
            return
        }
        connection.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val reply = produceReply()
                if (reply != null && canSendOn(connection.scope)) runLogged(failureMessage) { transport.sendReply(reply) }
            } finally {
                withContext(NonCancellable) {
                    connection.activeIdsMutex.withLock { connection.activeIds.remove(id) }
                }
            }
        }
    }

    private suspend fun raceWithCancellation(
        connection: ConnectionSession,
        id: String,
        block: suspend () -> HiddenProtocolReply?,
    ): HiddenProtocolReply? = coroutineScope {
        val reply = AtomicReference<HiddenProtocolReply?>(null)
        val cancelled = AtomicBoolean(false)
        val workJob = launch(start = CoroutineStart.LAZY) { reply.set(block()) }
        val cancelJob = launch(start = CoroutineStart.UNDISPATCHED) {
            connection.cancellations.first { it == id }
            cancelled.set(true)
            workJob.cancel()
        }
        workJob.start()
        workJob.join()
        cancelJob.cancel()
        if (cancelled.get()) null else reply.get()
    }

    private suspend fun executeGuardedReply(
        scope: CoroutineScope,
        id: String,
        failureMessage: String,
        execute: suspend () -> HiddenProtocolReply,
    ): HiddenProtocolReply? {
        if (!canSendOn(scope)) return null
        return try {
            execute()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            log { error.message ?: failureMessage }
            HiddenProtocolReply.Failure(id, deviceErrorFromThrowable(error, "adb_failed"))
        }
    }

    private suspend fun sendDuplicateRequestFailure(scope: CoroutineScope, id: String) {
        if (!canSendOn(scope)) return
        val reply = HiddenProtocolReply.Failure(id, DeviceError("invalid_arguments", "Duplicate active request id."))
        runLogged("Send duplicate request failure.") { transport.sendReply(reply) }
    }

    private fun canReconnect(): Boolean =
        !shutdownRequested.get() && displays.state.value.alwaysOn && transport.hasReconnectListener()

    private suspend fun resetClientConnection() {
        runLogged("Cancel connection handlers.") { cancelAndJoinConnectionScope() }
        runLogged("Disable preview.") { disablePreview() }
        owners.clear()
        runLogged("Recover input.") { recoverInputMethodLogged() }
        runLogged("Close active connection.") { transport.closeActiveConnection() }
        runLogged("Release current display owner.") { displays.releaseCurrentOwner() }
    }

    private suspend fun performFullShutdownCleanup() {
        runLogged("Close reconnect listener.") { transport.closeReconnectListener() }
        runLogged("Cancel connection handlers.") { cancelAndJoinConnectionScope() }
        owners.clear()
        runLogged("Close preview.") { preview.close() }
        runLogged("Recover input.") { recoverInputMethodLogged() }
        runLogged("Close displays.") { displays.close() }
        runLogged("Release process lock.") { processLock.release() }
    }

    private suspend fun shutdownResources() {
        if (cleanedUp.compareAndSet(false, true)) performFullShutdownCleanup()
        runLogged("Close active connection.") { transport.closeActiveConnection() }
        serverScope.cancel()
    }

    private suspend fun cancelAndJoinConnectionScope() {
        val connection = activeConnection.getAndSet(null) ?: return
        val job = connection.scope.coroutineContext[Job]
        job?.cancel()
        job?.join()
    }

    private suspend fun disablePreview() {
        val pkg = appPackage.get() ?: return
        preview.setEnabled(false, pkg).handleFailure { log { "${it.code}: ${it.message}" } }
    }

    private suspend fun recoverInputMethodLogged() {
        val pkg = appPackage.get() ?: return
        textInput.recoverInputMethod(pkg).handleFailure { log { "${it.code}: ${it.message}" } }
    }

    private fun canContinueServing(): Boolean = serverScope.isActive && !shutdownRequested.get()

    private fun canSendOn(scope: CoroutineScope): Boolean = scope.isActive && !shutdownRequested.get()

    private suspend fun runLogged(failureMessage: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            log { error.message ?: failureMessage }
        }
    }
}
