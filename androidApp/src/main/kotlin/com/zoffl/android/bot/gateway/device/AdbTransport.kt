package com.zoffl.android.bot.gateway.device

import android.content.Context
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.map
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer

class AdbTransport(
    context: Context,
    identityStore: AdbIdentityStore,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val lock = ReentrantLock()
    private val adbPool = AdbClientPool(identityStore)
    private val endpointClient = AdbHelperEndpointClient(context, dispatchers.io)
    private val mutableEvents = MutableSharedFlow<AdbTransportEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: Flow<AdbTransportEvent> = mutableEvents.asSharedFlow()
    private val mutablePreviewEvents = MutableSharedFlow<AdbPreviewEvent>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val previewEvents: Flow<AdbPreviewEvent> = mutablePreviewEvents.asSharedFlow()
    private val incomingDispatcher = AdbIncomingDispatcher(
        emitTransportEvent = { mutableEvents.tryEmit(it) },
        emitPreviewEvent = { mutablePreviewEvents.tryEmit(it) },
    )
    @Volatile private var current: AdbTransportStatus = AdbTransportStatus.Disconnected()
    private var attempt: AdbConnectionAttempt? = null
    private var session: AdbSession? = null

    fun status(): AdbTransportStatus = current

    fun requireConnected(): Result<Unit, DeviceError> = lock.withLock {
        if (session != null) Result.Success(Unit) else Result.Failure(adbDisconnectedError())
    }

    suspend fun connect(port: Int, allowAuthorizationPrompt: Boolean = false): Result<Unit, String> =
        if (port in 1..65535) startHelper(port, allowAuthorizationPrompt)
        else Result.Failure("Enter a valid connection port.")

    suspend fun restartHelper(): Result<Unit, String> =
        if (current is AdbTransportStatus.Connected) Result.Success(Unit) else startHelper(null, false)

    suspend fun disconnect(expectedGeneration: Long? = null): Boolean = withContext(dispatchers.io) {
        if (expectedGeneration != null) return@withContext closeSession(expectedGeneration, unsolicited = false)
        var completed = false
        try {
            shutdownHelperBeforeDisconnect()
            completed = true
            closeSession(null, unsolicited = false)
        } finally {
            if (!completed) closeSession(null, unsolicited = false)
        }
    }

    private suspend fun shutdownHelperBeforeDisconnect() {
        if (lock.withLock { session != null }) {
            try {
                withTimeoutOrNull(1_500.milliseconds) {
                    rpc("", "shutdown", WireEmptyAdbArgs.serializer(), WireEmptyAdbArgs())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        } else {
            endpointClient.readHelperEndpoint()?.let { endpointClient.shutdownSavedHelper(it) }
        }
        endpointClient.clearHelperEndpoint()
    }

    suspend fun bindOwner(owner: String, policy: DisplayPolicy): Result<Unit, DeviceError> =
        rpc(owner, "bind-owner", WireBindOwnerArgs.serializer(), WireBindOwnerArgs(policy.name)).map {}

    suspend fun clearTarget(owner: String): Result<Unit, DeviceError> =
        rpc(owner, "clear", WireEmptyAdbArgs.serializer(), WireEmptyAdbArgs()).map {}

    suspend fun setPreviewEnabled(enabled: Boolean): Result<Unit, DeviceError> =
        rpc("", "preview", WirePreviewArgs.serializer(), WirePreviewArgs(enabled)).map {}

    suspend fun setVirtualScreenAlwaysOn(enabled: Boolean): Result<Unit, DeviceError> =
        rpc("", "virtual-screen-policy", WireVirtualScreenPolicyArgs.serializer(), WireVirtualScreenPolicyArgs(enabled)).map {}

    suspend fun launchHidden(owner: String, spec: IntentLaunchSpec): Result<HiddenDisplayLaunch, DeviceError> =
        rpc(owner, "launch", WireIntentSpec.serializer(), toWireIntentSpec(spec)).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> decodeAdbLaunchReply(result.value)
            }
        }

    suspend fun launchVisible(owner: String, spec: IntentLaunchSpec): Result<Unit, DeviceError> =
        rpc(owner, "visible-launch", WireIntentSpec.serializer(), toWireIntentSpec(spec)).map {}

    suspend fun displayGeometry(owner: String, targetGeneration: Long? = null): Result<HiddenDisplayGeometry, DeviceError> =
        rpc(owner, "display", WireTargetArgs.serializer(), WireTargetArgs(targetGeneration), targetGeneration).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> decodeAdbGeometry(result.value)
            }
        }

    suspend fun capture(owner: String, targetGeneration: Long? = null): Result<HiddenCaptureResult, DeviceError> =
        rpc(owner, "capture", WireTargetArgs.serializer(), WireTargetArgs(targetGeneration), targetGeneration).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> decodeAdbCaptureReply(result.value)
            }
        }

    suspend fun swipe(
        owner: String, operation: String, x: Float, y: Float, x2: Float, y2: Float, durationMs: Int,
        geometry: HiddenDisplayGeometry, targetGeneration: Long? = null,
    ): Result<Unit, DeviceError> = rpc(
        owner,
        operation,
        WireSwipeArgs.serializer(),
        WireSwipeArgs(x, y, x2, y2, durationMs, geometry.screenWidth, geometry.screenHeight, geometry.rotation, targetGeneration),
        targetGeneration,
    ).map {}

    suspend fun press(owner: String, action: String, targetGeneration: Long? = null): Result<Unit, DeviceError> =
        rpc(owner, "press", WirePressArgs.serializer(), WirePressArgs(action, targetGeneration), targetGeneration).map {}

    suspend fun typeText(owner: String, leaseToken: String, leaseDeadline: Long, value: String, targetGeneration: Long? = null): Result<Unit, DeviceError> =
        rpc(owner, "type", WireTypeArgs.serializer(), WireTypeArgs(value, owner, leaseToken, leaseDeadline, targetGeneration), targetGeneration).map {}

    suspend fun editorAction(owner: String, leaseToken: String, leaseDeadline: Long, targetGeneration: Long? = null): Result<Unit, DeviceError> =
        rpc(owner, "editor-action", WireEditorActionArgs.serializer(), WireEditorActionArgs(owner, leaseToken, leaseDeadline, targetGeneration), targetGeneration).map {}

    suspend fun apps(owner: String, query: String): Result<List<InstalledApp>, DeviceError> =
        decodeAppsRpcResult(rpc(owner, "apps", WireAppsArgs.serializer(), WireAppsArgs(nonEmptyAdbQuery(query))))

    private fun decodeAppsRpcResult(result: Result<String, DeviceError>): Result<List<InstalledApp>, DeviceError> =
        when (result) {
            is Result.Failure -> result
            is Result.Success -> decodeAdbAppsReply(result.value)
        }

    suspend fun unlockScreen(owner: String, kind: CredentialKind, secret: String): Result<Unit, DeviceError> =
        rpc(owner, "unlock-screen", WireUnlockScreenArgs.serializer(), WireUnlockScreenArgs(kind.name, secret)).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> validateScreenUnlockEnvelope(result.value)
            }
        }

    private sealed interface BeginConnectResult {
        data object AlreadyConnected : BeginConnectResult
        data class Started(val retired: AdbConnectionAttempt?) : BeginConnectResult
    }

    private suspend fun startHelper(port: Int?, allowAuthorizationPrompt: Boolean): Result<Unit, String> =
        withContext(dispatchers.io) {
            startHelperOnIo(port, allowAuthorizationPrompt)
        }

    private suspend fun startHelperOnIo(port: Int?, allowAuthorizationPrompt: Boolean): Result<Unit, String> {
        val savedEndpoint = endpointClient.readHelperEndpoint()
        if (!canStartHelper(port, savedEndpoint)) {
            return Result.Failure("Android debugging disconnected.")
        }
        val caller = currentCoroutineContext()
        val connecting = AdbConnectionAttempt()
        val begun = beginConnecting(caller, connecting)
        if (begun !is BeginConnectResult.Started) return Result.Success(Unit)
        begun.retired?.close()
        return runConnectingAttempt(caller, connecting, savedEndpoint, port, allowAuthorizationPrompt)
    }

    private suspend fun canStartHelper(port: Int?, savedEndpoint: HelperReconnectEndpoint?): Boolean =
        port != null || savedEndpoint != null || adbPool.isConnected()

    private fun beginConnecting(caller: CoroutineContext, connecting: AdbConnectionAttempt): BeginConnectResult = lock.withLock {
        caller.ensureActive()
        if (session != null) return BeginConnectResult.AlreadyConnected
        val previous = current
        val oldAttempt = attempt
        attempt = connecting
        publish(AdbTransportStatus.Connecting(previous.generation + 1, previous.authorization))
        BeginConnectResult.Started(oldAttempt)
    }

    private suspend fun runConnectingAttempt(
        caller: CoroutineContext,
        connecting: AdbConnectionAttempt,
        savedEndpoint: HelperReconnectEndpoint?,
        port: Int?,
        allowAuthorizationPrompt: Boolean,
    ): Result<Unit, String> {
        val cancelHook = caller[Job]?.invokeOnCompletion { connecting.close() }
        return try {
            connectAndActivateHelper(caller, connecting, savedEndpoint, port, allowAuthorizationPrompt)
        } catch (error: Exception) {
            mapStartHelperFailure(error)
        } finally {
            finishConnectingAttempt(connecting, cancelHook)
        }
    }

    private suspend fun connectAndActivateHelper(
        caller: CoroutineContext,
        connecting: AdbConnectionAttempt,
        savedEndpoint: HelperReconnectEndpoint?,
        port: Int?,
        allowAuthorizationPrompt: Boolean,
    ): Result<Unit, String> {
        val active = withTimeout(30.seconds) {
            establishHelperSession(connecting, savedEndpoint, port, allowAuthorizationPrompt)
        }.getOrElse { return Result.Failure(it) }
        return try {
            activateHelperSession(caller, connecting, active)
        } finally {
            closeIfUnadopted(active)
        }
    }

    private suspend fun establishHelperSession(
        connecting: AdbConnectionAttempt,
        savedEndpoint: HelperReconnectEndpoint?,
        port: Int?,
        allowAuthorizationPrompt: Boolean,
    ): Result<AdbSession, String> {
        val reconnected = tryReconnectSavedHelper(connecting, savedEndpoint)
        if (reconnected != null) return Result.Success(reconnected)
        if (connecting.isClosed()) return Result.Failure("Android debugging setup was cancelled.")
        return bootstrapHelperIfAvailable(connecting, port, allowAuthorizationPrompt)
    }

    private suspend fun tryReconnectSavedHelper(
        connecting: AdbConnectionAttempt,
        savedEndpoint: HelperReconnectEndpoint?,
    ): AdbSession? = if (savedEndpoint != null) endpointClient.reconnectSavedHelper(connecting, savedEndpoint) else null

    private suspend fun bootstrapHelperIfAvailable(
        connecting: AdbConnectionAttempt,
        port: Int?,
        allowAuthorizationPrompt: Boolean,
    ): Result<AdbSession, String> {
        if (port == null && !adbPool.isConnected()) return Result.Failure("Android debugging disconnected.")
        return bootstrapHelper(connecting, port, allowAuthorizationPrompt)
    }

    private suspend fun activateHelperSession(
        caller: CoroutineContext,
        connecting: AdbConnectionAttempt,
        active: AdbSession,
    ): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        if (!acceptConnectedSession(caller, connecting, active)) {
            return Result.Failure("Android debugging setup was cancelled.")
        }
        scope.launch { read(active) }
        scope.launch { write(active) }
        return Result.Success(Unit)
    }

    private fun acceptConnectedSession(caller: CoroutineContext, connecting: AdbConnectionAttempt, active: AdbSession): Boolean =
        lock.withLock {
            caller.ensureActive()
            if (attempt !== connecting) return false
            connecting.release(active.socket())
            attempt = null
            session = active
            active.setGeneration(current.generation + 1)
            publish(AdbTransportStatus.Connected(active.generation(), AdbAuthorization.Accepted))
            true
        }

    private fun finishConnectingAttempt(connecting: AdbConnectionAttempt, cancelHook: DisposableHandle?) {
        cancelHook?.dispose()
        lock.withLock {
            if (attempt === connecting) {
                attempt = null
                publish(AdbTransportStatus.Disconnected(current.generation, current.authorization))
            }
        }
        connecting.close()
    }

    private fun closeIfUnadopted(connected: AdbSession) {
        if (lock.withLock { session !== connected }) connected.close()
    }

    private suspend fun bootstrapHelper(connecting: AdbConnectionAttempt, port: Int?, allowAuthorizationPrompt: Boolean): Result<AdbSession, String> {
        val manager = connectAdbForBootstrap(connecting, port, allowAuthorizationPrompt).getOrElse { return Result.Failure(it) }
        clearPairingRequiredIfNeeded(connecting)
        return endpointClient.launchAndHandshakeHelper(connecting, manager)
    }

    private suspend fun connectAdbForBootstrap(
        connecting: AdbConnectionAttempt,
        port: Int?,
        allowAuthorizationPrompt: Boolean,
    ): Result<AdbConnectionManager, String> = try {
        adbPool.connect(port, allowAuthorizationPrompt)
    } catch (_: AdbAuthenticationFailedException) {
        pairingRequired(connecting)
    } catch (_: AdbPairingRequiredException) {
        pairingRequired(connecting)
    }

    private fun clearPairingRequiredIfNeeded(connecting: AdbConnectionAttempt) {
        lock.withLock {
            val previous = current
            if (attempt === connecting && previous.authorization == AdbAuthorization.PairingRequired) {
                publish(AdbTransportStatus.Connecting(previous.generation, AdbAuthorization.Unknown))
            }
        }
    }

    private fun pairingRequired(connecting: AdbConnectionAttempt): Result.Failure<String> {
        lock.withLock {
            if (attempt === connecting) publish(AdbTransportStatus.Connecting(current.generation, AdbAuthorization.PairingRequired))
        }
        return Result.Failure("Pair with Android debugging in Settings to use device control.")
    }

    private suspend fun <T> rpc(
        owner: String,
        operation: String,
        serializer: KSerializer<T>,
        args: T,
        targetGeneration: Long? = null,
    ): Result<String, DeviceError> = withContext(dispatchers.io) {
        val id = UUID.randomUUID().toString()
        val encoded = encodeAdbRequest(id, owner, operation, serializer, args)
            .getOrElse { return@withContext Result.Failure(it) }
        val replies = Channel<Result<String, DeviceError>>(1)
        val active = enqueuePendingRequest(id, owner, targetGeneration, replies, encoded)
            .getOrElse { return@withContext Result.Failure(it) }
        awaitRpcReply(active, id, replies)
    }

    private fun enqueuePendingRequest(
        id: String,
        owner: String,
        targetGeneration: Long?,
        replies: Channel<Result<String, DeviceError>>,
        encoded: ByteArray,
    ): Result<AdbSession, DeviceError> = lock.withLock {
        val activeSession = session ?: return Result.Failure(adbDisconnectedError())
        if (activeSession.pendingCount() >= 32) {
            return Result.Failure(DeviceError("busy", "Too many pending phone commands."))
        }
        activeSession.putPending(id, AdbPendingRequest(owner, targetGeneration, replies, encoded))
        Result.Success(activeSession)
    }

    private suspend fun awaitRpcReply(
        active: AdbSession,
        id: String,
        replies: Channel<Result<String, DeviceError>>,
    ): Result<String, DeviceError> = try {
        withTimeout(30.seconds) { replies.receive() }
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Result.Failure(DeviceError("adb_timeout", "Android debugging command timed out."))
    } finally {
        finishPendingRequest(active, id, replies)
    }

    private fun finishPendingRequest(
        active: AdbSession,
        id: String,
        replies: Channel<Result<String, DeviceError>>,
    ) {
        lock.withLock {
            val pending = active.removePending(id)
            if (pending != null) cancelDispatchedRequestLocked(active, id, pending)
        }
        replies.close()
    }

    private fun cancelDispatchedRequestLocked(active: AdbSession, id: String, pending: AdbPendingRequest) {
        if (!pending.hasUnsentFrame()) enqueueCancellationIfActiveLocked(active, id)
    }

    private fun enqueueCancellationIfActiveLocked(active: AdbSession, id: String) {
        if (session === active) {
            active.enqueueCancel(id)
        }
    }

    private suspend fun write(active: AdbSession) {
        runAdbSessionWriteLoop(
            active = active,
            nextFrame = { lock.withLock { if (session === active) active.nextFrame() else null } },
            onRetire = ::retire,
        )
    }

    private fun closeSession(expectedGeneration: Long?, unsolicited: Boolean): Boolean {
        val retired = detachActiveSession(expectedGeneration, unsolicited) ?: return false
        retired.first?.close()
        retired.second?.close()
        return true
    }

    private fun detachActiveSession(expectedGeneration: Long?, unsolicited: Boolean): Pair<AdbSession?, AdbConnectionAttempt?>? =
        lock.withLock {
            val previous = current
            if (isAdbGenerationMismatch(expectedGeneration, previous.generation)) return null
            val oldSession = session
            val oldAttempt = attempt
            session = null
            attempt = null
            val auth = if (expectedGeneration == null) AdbAuthorization.Unknown else previous.authorization
            publish(AdbTransportStatus.Disconnected(previous.generation + 1, auth), disconnected = unsolicited)
            oldSession?.failAllPending(Result.Failure(adbDisconnectedError()))
            oldSession to oldAttempt
        }

    private fun retire(active: AdbSession) {
        if (lock.withLock { session !== active }) return
        closeSession(expectedGeneration = active.generation(), unsolicited = true)
    }

    private suspend fun read(active: AdbSession) {
        try {
            adbSessionLines(active, dispatchers.io)
                .takeWhile { line -> handleIncomingLine(active, line) }
                .collect { }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        } finally {
            retire(active)
        }
    }

    private fun handleIncomingLine(active: AdbSession, line: String): Boolean {
        val value = decodeIncomingAdbEvent(line) ?: return true
        return lock.withLock {
            if (session !== active) return false
            incomingDispatcher.dispatch(active, value, line)
            true
        }
    }

    private fun publish(next: AdbTransportStatus, disconnected: Boolean = false) {
        current = next
        mutableEvents.tryEmit(AdbTransportEvent.StatusChanged(next, disconnected))
    }
}
