package com.zoffl.android.bot.gateway.device

import android.content.Context
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer

private data class DetachedSession(
    val session: AdbSession?,
    val attempt: AdbConnectionAttempt?,
    val scope: CoroutineScope?,
    val status: AdbTransportStatus,
)

class AdbTransport(
    context: Context,
    identityStore: AdbIdentityStore,
    private val dispatchers: AppDispatchers,
) {
    private val lifecycleLock = Mutex()
    private val lock = ReentrantLock()
    private val adbClient = AdbClientHolder(identityStore, dispatchers.io)
    private val endpointClient = AdbHelperEndpointClient(context, dispatchers.io)
    private val incomingDispatcher = AdbIncomingDispatcher()
    private val mutableStatusEvents = MutableSharedFlow<AdbTransportStatus>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val statusEvents: Flow<AdbTransportStatus> = mutableStatusEvents.asSharedFlow()
    private val mutableTakeoverEvents = MutableSharedFlow<AdbTakeoverEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.SUSPEND)
    val takeoverEvents: Flow<AdbTakeoverEvent> = mutableTakeoverEvents.asSharedFlow()
    private val mutablePreviewEvents = MutableSharedFlow<AdbPreviewEvent>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val previewEvents: Flow<AdbPreviewEvent> = mutablePreviewEvents.asSharedFlow()
    private var current: AdbTransportStatus = AdbTransportStatus.Disconnected()
    private var sessionGeneration: Long = 0L
    private var attempt: AdbConnectionAttempt? = null
    private var session: AdbSession? = null
    private var sessionScope: CoroutineScope? = null

    fun requireConnected(): Result<Unit, DeviceError> = lock.withLock {
        if (session != null) Result.Success(Unit) else Result.Failure(adbDisconnectedError())
    }

    suspend fun connect(port: Int, allowAuthorizationPrompt: Boolean = false): Result<Unit, String> =
        if (port in 1..65535) withContext(dispatchers.io) {
            lifecycleLock.withLock { connectHelperLocked(port, allowAuthorizationPrompt) }
        } else {
            Result.Failure("Enter a valid connection port.")
        }

    suspend fun reconnectHelper(): Result<Unit, String> = withContext(dispatchers.io) {
        lifecycleLock.withLock {
            if (lock.withLock { current is AdbTransportStatus.Connected }) Result.Success(Unit)
            else connectHelperLocked(null, false)
        }
    }

    suspend fun disconnect(shutdownHelper: Boolean = true): Result<Unit, String> = withContext(dispatchers.io) {
        lifecycleLock.withLock {
            if (shutdownHelper) disconnectActiveSession() else closeSession(null)
            Result.Success(Unit)
        }
    }

    private suspend fun disconnectActiveSession() {
        try {
            shutdownHelperBeforeDisconnect()
        } finally {
            closeSession(null)
        }
    }

    private suspend fun shutdownHelperBeforeDisconnect() {
        if (lock.withLock { session != null }) {
            captureResult({}) {
                withTimeoutOrNull(1_500.milliseconds) {
                    rpc("", "shutdown", WireEmptyAdbArgs.serializer(), WireEmptyAdbArgs())
                }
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
        rpc(owner, "launch", WireIntentSpec.serializer(), toWireIntentSpec(spec)).flatMap(::decodeAdbLaunchReply)

    suspend fun launchVisible(owner: String, spec: IntentLaunchSpec): Result<Unit, DeviceError> =
        rpc(owner, "visible-launch", WireIntentSpec.serializer(), toWireIntentSpec(spec)).map {}

    suspend fun displayGeometry(owner: String, targetGeneration: Long? = null): Result<HiddenDisplayGeometry, DeviceError> =
        rpc(owner, "display", WireTargetArgs.serializer(), WireTargetArgs(targetGeneration), targetGeneration).flatMap(::decodeAdbGeometry)

    suspend fun capture(owner: String, targetGeneration: Long? = null): Result<HiddenCaptureResult, DeviceError> =
        rpc(owner, "capture", WireTargetArgs.serializer(), WireTargetArgs(targetGeneration), targetGeneration).flatMap(::decodeAdbCaptureReply)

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
        rpc(owner, "apps", WireAppsArgs.serializer(), WireAppsArgs(query.ifEmpty { null })).flatMap(::decodeAdbAppsReply)

    suspend fun unlockScreen(owner: String, kind: CredentialKind, secret: String): Result<Unit, DeviceError> =
        rpc(owner, "unlock-screen", WireUnlockScreenArgs.serializer(), WireUnlockScreenArgs(kind.name, secret)).flatMap(::validateScreenUnlockEnvelope)

    private sealed interface BeginConnectResult {
        data object AlreadyConnected : BeginConnectResult
        data class Started(val retired: AdbConnectionAttempt?, val status: AdbTransportStatus) : BeginConnectResult
    }

    private suspend fun connectHelperLocked(port: Int?, allowAuthorizationPrompt: Boolean): Result<Unit, String> {
        val savedEndpoint = endpointClient.readHelperEndpoint()
        if (!canStartHelper(port, savedEndpoint)) {
            return Result.Failure("Android debugging disconnected.")
        }
        val caller = currentCoroutineContext()
        val connecting = AdbConnectionAttempt()
        val begun = beginConnecting(caller, connecting)
        if (begun !is BeginConnectResult.Started) return Result.Success(Unit)
        mutableStatusEvents.tryEmit(begun.status)
        begun.retired?.close()
        return runConnectingAttempt(caller, connecting, savedEndpoint, port, allowAuthorizationPrompt)
    }

    private suspend fun canStartHelper(port: Int?, savedEndpoint: HelperReconnectEndpoint?): Boolean =
        port != null || savedEndpoint != null || adbClient.isConnected()

    private fun beginConnecting(caller: CoroutineContext, connecting: AdbConnectionAttempt): BeginConnectResult = lock.withLock {
        caller.ensureActive()
        if (session != null) return BeginConnectResult.AlreadyConnected
        val previous = current
        val oldAttempt = attempt
        attempt = connecting
        sessionGeneration += 1L
        val next = AdbTransportStatus.Connecting(previous.authorization)
        current = next
        BeginConnectResult.Started(oldAttempt, next)
    }

    private suspend fun runConnectingAttempt(
        caller: CoroutineContext, connecting: AdbConnectionAttempt, savedEndpoint: HelperReconnectEndpoint?,
        port: Int?, allowAuthorizationPrompt: Boolean,
    ): Result<Unit, String> = try {
        captureResult(::startHelperErrorMessage) {
            connectAndActivateHelper(caller, connecting, savedEndpoint, port, allowAuthorizationPrompt)
        }.flatMap { it }
    } finally {
        finishConnectingAttempt(connecting)
    }

    private suspend fun connectAndActivateHelper(
        caller: CoroutineContext, connecting: AdbConnectionAttempt, savedEndpoint: HelperReconnectEndpoint?,
        port: Int?, allowAuthorizationPrompt: Boolean,
    ): Result<Unit, String> {
        val established = withTimeoutOrNull(30.seconds) {
            establishHelperSession(connecting, savedEndpoint, port, allowAuthorizationPrompt)
        }
        currentCoroutineContext().ensureActive()
        val active = (established ?: return Result.Failure("Android debugging connection timed out."))
            .getOrElse { return Result.Failure(it) }
        return try { activateHelperSession(caller, connecting, active) } finally { closeIfUnadopted(active) }
    }

    private suspend fun establishHelperSession(
        connecting: AdbConnectionAttempt, savedEndpoint: HelperReconnectEndpoint?,
        port: Int?, allowAuthorizationPrompt: Boolean,
    ): Result<AdbSession, String> {
        val reconnected = savedEndpoint?.let { endpointClient.reconnectSavedHelper(connecting, it) }
        if (reconnected != null) return Result.Success(reconnected)
        if (connecting.isClosed()) return Result.Failure("Android debugging setup was cancelled.")
        return bootstrapHelperIfAvailable(connecting, port, allowAuthorizationPrompt)
    }

    private suspend fun bootstrapHelperIfAvailable(connecting: AdbConnectionAttempt, port: Int?, allowAuthorizationPrompt: Boolean): Result<AdbSession, String> {
        if (port == null && !adbClient.isConnected()) return Result.Failure("Android debugging disconnected.")
        return bootstrapHelper(connecting, port, allowAuthorizationPrompt)
    }

    private suspend fun activateHelperSession(caller: CoroutineContext, connecting: AdbConnectionAttempt, active: AdbSession): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        val activeScope = CoroutineScope(Job() + dispatchers.io)
        val connected = acceptConnectedSession(caller, connecting, active, activeScope)
        if (connected == null) {
            activeScope.cancel()
            return Result.Failure("Android debugging setup was cancelled.")
        }
        mutableStatusEvents.tryEmit(connected)
        activeScope.launch { runReadLoop(active) }
        activeScope.launch { runWriteLoop(active) }
        return Result.Success(Unit)
    }

    private fun acceptConnectedSession(
        caller: CoroutineContext, connecting: AdbConnectionAttempt, active: AdbSession, activeScope: CoroutineScope,
    ): AdbTransportStatus.Connected? = lock.withLock {
        caller.ensureActive()
        if (attempt !== connecting) return null
        connecting.release(active.socket())
        attempt = null
        session = active
        sessionScope = activeScope
        sessionGeneration += 1L
        active.setGeneration(sessionGeneration)
        AdbTransportStatus.Connected(AdbAuthorization.Accepted).also { current = it }
    }

    private fun finishConnectingAttempt(connecting: AdbConnectionAttempt) {
        val disconnected = lock.withLock {
            if (attempt !== connecting) return@withLock null
            attempt = null
            val next = AdbTransportStatus.Disconnected(current.authorization)
            current = next
            next
        }
        if (disconnected != null) mutableStatusEvents.tryEmit(disconnected)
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
        adbClient.connect(port, allowAuthorizationPrompt)
    } catch (_: AdbAuthenticationFailedException) {
        pairingRequired(connecting)
    } catch (_: AdbPairingRequiredException) {
        pairingRequired(connecting)
    }

    private fun clearPairingRequiredIfNeeded(connecting: AdbConnectionAttempt) {
        emitStatusIfPresent(lock.withLock { clearPairingRequiredLocked(connecting) })
    }

    private fun clearPairingRequiredLocked(connecting: AdbConnectionAttempt): AdbTransportStatus? =
        if (current.authorization == AdbAuthorization.PairingRequired) {
            updateConnectingAuthorizationLocked(connecting, AdbAuthorization.Unknown)
        } else {
            null
        }

    private fun pairingRequired(connecting: AdbConnectionAttempt): Result.Failure<String> {
        emitStatusIfPresent(lock.withLock { updateConnectingAuthorizationLocked(connecting, AdbAuthorization.PairingRequired) })
        return Result.Failure("Pair with Android debugging in Settings to use device control.")
    }

    private fun updateConnectingAuthorizationLocked(
        connecting: AdbConnectionAttempt,
        authorization: AdbAuthorization,
    ): AdbTransportStatus? =
        if (attempt === connecting) {
            AdbTransportStatus.Connecting(authorization).also { current = it }
        } else {
            null
        }

    private fun emitStatusIfPresent(status: AdbTransportStatus?) {
        if (status != null) mutableStatusEvents.tryEmit(status)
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
        val reply = withTimeoutOrNull(30.seconds) {
            replies.receiveCatching().getOrNull() ?: Result.Failure(adbDisconnectedError())
        }
        currentCoroutineContext().ensureActive()
        reply ?: Result.Failure(DeviceError("adb_timeout", "Android debugging command timed out."))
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
        if (!pending.hasUnsentFrame() && session === active) active.enqueueCancel(id)
    }

    private suspend fun runWriteLoop(active: AdbSession) {
        try {
            active.forEachOutgoingSignal { drainOutgoingFrames(active) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        } finally {
            retire(active)
        }
    }

    private fun drainOutgoingFrames(active: AdbSession) {
        while (true) {
            val frame = lock.withLock { if (session === active) active.takeNextFrame() else null } ?: break
            active.write(frame)
        }
    }

    private fun closeSession(expectedGeneration: Long?) {
        val detached = detachActiveSession(expectedGeneration) ?: return
        mutableStatusEvents.tryEmit(detached.status)
        detached.session?.close()
        detached.attempt?.close()
        detached.scope?.cancel()
    }

    private fun detachActiveSession(expectedGeneration: Long?): DetachedSession? = lock.withLock {
        val previous = current
        if (expectedGeneration != null && expectedGeneration != sessionGeneration) return null
        val oldSession = session
        val oldAttempt = attempt
        val oldScope = sessionScope
        session = null
        attempt = null
        sessionScope = null
        sessionGeneration += 1L
        val auth = if (expectedGeneration == null) AdbAuthorization.Unknown else previous.authorization
        val next = AdbTransportStatus.Disconnected(auth)
        current = next
        oldSession?.failAllPending(Result.Failure(adbDisconnectedError()))
        DetachedSession(oldSession, oldAttempt, oldScope, next)
    }

    private fun retire(active: AdbSession) {
        if (lock.withLock { session !== active }) return
        closeSession(expectedGeneration = active.generation())
    }

    private suspend fun runReadLoop(active: AdbSession) {
        try {
            adbSessionLines(active, dispatchers.io)
                .takeWhile { lineResult -> handleIncomingLineResult(active, lineResult) }
                .collect { }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        } finally {
            retire(active)
        }
    }

    private suspend fun handleIncomingLineResult(active: AdbSession, lineResult: Result<String, DeviceError>): Boolean =
        when (lineResult) {
            is Result.Failure -> false
            is Result.Success -> handleIncomingLine(active, lineResult.value)
        }

    private suspend fun handleIncomingLine(active: AdbSession, line: String): Boolean {
        val value = decodeIncomingAdbEvent(line) ?: return true
        val event = lock.withLock {
            if (session !== active) return false
            incomingDispatcher.dispatch(active, value, line)
        }
        emitIncomingEvent(event)
        return true
    }

    private suspend fun emitIncomingEvent(event: AdbIncomingEvent?) {
        when (event) {
            is AdbIncomingEvent.TargetTakenOver -> mutableTakeoverEvents.emit(event.event)
            is AdbIncomingEvent.Preview -> mutablePreviewEvents.tryEmit(event.event)
            null -> Unit
        }
    }
}
