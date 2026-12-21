package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.AppDispatchers
import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.writeAtomically
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

enum class AdbAuthorization { Unknown, Accepted, PairingRequired }

sealed interface AdbTransportStatus {
    data class Disconnected(val generation: Long = 0, val authorization: AdbAuthorization = AdbAuthorization.Unknown) : AdbTransportStatus
    data class Connecting(val generation: Long = 0, val authorization: AdbAuthorization = AdbAuthorization.Unknown) : AdbTransportStatus
    data class Connected(val generation: Long = 0, val authorization: AdbAuthorization = AdbAuthorization.Accepted) : AdbTransportStatus
}

val AdbTransportStatus.generation: Long
    get() = when (this) {
        is AdbTransportStatus.Disconnected -> generation
        is AdbTransportStatus.Connecting -> generation
        is AdbTransportStatus.Connected -> generation
    }

val AdbTransportStatus.authorization: AdbAuthorization
    get() = when (this) {
        is AdbTransportStatus.Disconnected -> authorization
        is AdbTransportStatus.Connecting -> authorization
        is AdbTransportStatus.Connected -> authorization
    }

sealed interface AdbTransportEvent {
    data class StatusChanged(val status: AdbTransportStatus, val disconnected: Boolean = false) : AdbTransportEvent
    data class TargetTakenOver(val owner: String, val connectionGeneration: Long, val targetGeneration: Long) : AdbTransportEvent
}

sealed interface AdbPreviewEvent {
    data class Inactive(val connectionGeneration: Long) : AdbPreviewEvent
    data class Active(
        val connectionGeneration: Long,
        val width: Int,
        val height: Int,
    ) : AdbPreviewEvent
}

val AdbPreviewEvent.connectionGeneration: Long
    get() = when (this) {
        is AdbPreviewEvent.Inactive -> connectionGeneration
        is AdbPreviewEvent.Active -> connectionGeneration
    }

class AdbTransport(
    private val context: Context,
    private val identityStore: AdbIdentityStore,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val lock = ReentrantLock()
    private val adbLock = Mutex()
    private val mutableEvents = MutableSharedFlow<AdbTransportEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: Flow<AdbTransportEvent> = mutableEvents.asSharedFlow()
    private val mutablePreviewEvents = MutableSharedFlow<AdbPreviewEvent>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val previewEvents: Flow<AdbPreviewEvent> = mutablePreviewEvents.asSharedFlow()
    @Volatile private var current: AdbTransportStatus = AdbTransportStatus.Disconnected()
    private var attempt: Attempt? = null
    private var session: Session? = null
    private var adbManager: Manager? = null

    fun status(): AdbTransportStatus = current

    fun requireConnected(): Result<Unit, DeviceError> = lock.withLock {
        if (session != null) Result.Success(Unit) else Result.Failure(disconnected())
    }

    suspend fun connect(port: Int, allowAuthorizationPrompt: Boolean = false): Result<Unit, String> =
        if (port in 1..65535) startHelper(port, allowAuthorizationPrompt)
        else Result.Failure("Enter a valid connection port.")

    suspend fun restartHelper(): Result<Unit, String> =
        if (current is AdbTransportStatus.Connected) Result.Success(Unit) else startHelper(null, false)

    suspend fun disconnect(expectedGeneration: Long? = null): Boolean = withContext(dispatchers.io) {
        if (expectedGeneration == null) {
            if (lock.withLock { session != null }) {
                try {
                    withTimeout(1_500L) { rpc("", "shutdown", WireEmptyAdbArgs.serializer(), WireEmptyAdbArgs()) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            } else {
                readHelperEndpoint()?.let { shutdownSavedHelper(it) }
            }
            clearHelperEndpoint()
        }
        closeSession(expectedGeneration, unsolicited = false)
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
                is Result.Success -> decodeLaunchReply(result.value)
            }
        }

    suspend fun launchVisible(owner: String, spec: IntentLaunchSpec): Result<Unit, DeviceError> =
        rpc(owner, "visible-launch", WireIntentSpec.serializer(), toWireIntentSpec(spec)).map {}

    suspend fun displayGeometry(owner: String, targetGeneration: Long? = null): Result<HiddenDisplayGeometry, DeviceError> =
        rpc(owner, "display", WireTargetArgs.serializer(), WireTargetArgs(targetGeneration), targetGeneration).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> decodeGeometry(result.value)
            }
        }

    suspend fun capture(owner: String, targetGeneration: Long? = null): Result<HiddenCaptureResult, DeviceError> =
        rpc(owner, "capture", WireTargetArgs.serializer(), WireTargetArgs(targetGeneration), targetGeneration).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> decodeCaptureReply(result.value)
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
        decodeAppsRpcResult(rpc(owner, "apps", WireAppsArgs.serializer(), WireAppsArgs(nonEmptyQuery(query))))

    private fun nonEmptyQuery(query: String): String? =
        if (query.isNotEmpty()) query else null

    private fun decodeAppsRpcResult(result: Result<String, DeviceError>): Result<List<InstalledApp>, DeviceError> =
        if (result is Result.Failure) result else decodeAppsReply((result as Result.Success).value)

    suspend fun unlockScreen(owner: String, kind: CredentialKind, secret: String): Result<Unit, DeviceError> =
        rpc(owner, "unlock-screen", WireUnlockScreenArgs.serializer(), WireUnlockScreenArgs(kind.name, secret)).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> validateScreenUnlockEnvelope(result.value)
            }
        }

    private sealed interface BeginConnectResult {
        data object AlreadyConnected : BeginConnectResult
        data class Started(val retired: Attempt?) : BeginConnectResult
    }

    private suspend fun startHelper(port: Int?, allowAuthorizationPrompt: Boolean): Result<Unit, String> =
        withContext(dispatchers.io) {
            startHelperOnIo(port, allowAuthorizationPrompt)
        }

    private suspend fun startHelperOnIo(port: Int?, allowAuthorizationPrompt: Boolean): Result<Unit, String> {
        val savedEndpoint = readHelperEndpoint()
        if (!canStartHelper(port, savedEndpoint)) {
            return Result.Failure("Android debugging disconnected.")
        }
        val caller = currentCoroutineContext()
        val connecting = Attempt()
        val begun = beginConnecting(caller, connecting)
        if (begun !is BeginConnectResult.Started) return Result.Success(Unit)
        begun.retired?.close()
        return runConnectingAttempt(caller, connecting, savedEndpoint, port, allowAuthorizationPrompt)
    }

    private suspend fun isAdbConnected(): Boolean = adbLock.withLock { isManagerConnected(adbManager) }

    private fun isManagerConnected(manager: Manager?): Boolean {
        if (manager == null) return false
        return manager.isConnected
    }

    private suspend fun canStartHelper(port: Int?, savedEndpoint: HelperReconnectEndpoint?): Boolean =
        port != null || savedEndpoint != null || isAdbConnected()

    private fun beginConnecting(caller: CoroutineContext, connecting: Attempt): BeginConnectResult = lock.withLock {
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
        connecting: Attempt,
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
        connecting: Attempt,
        savedEndpoint: HelperReconnectEndpoint?,
        port: Int?,
        allowAuthorizationPrompt: Boolean,
    ): Result<Unit, String> {
        val active = withTimeout(30_000) {
            establishHelperSession(connecting, savedEndpoint, port, allowAuthorizationPrompt)
        }.getOrElse { return Result.Failure(it) }
        return try {
            activateHelperSession(caller, connecting, active)
        } finally {
            closeIfUnadopted(active)
        }
    }

    private suspend fun establishHelperSession(
        connecting: Attempt,
        savedEndpoint: HelperReconnectEndpoint?,
        port: Int?,
        allowAuthorizationPrompt: Boolean,
    ): Result<Session, String> {
        val reconnected = tryReconnectSavedHelper(connecting, savedEndpoint)
        if (reconnected != null) return Result.Success(reconnected)
        if (connecting.isClosed()) return Result.Failure("Android debugging setup was cancelled.")
        return bootstrapHelperIfAvailable(connecting, port, allowAuthorizationPrompt)
    }

    private suspend fun tryReconnectSavedHelper(
        connecting: Attempt,
        savedEndpoint: HelperReconnectEndpoint?,
    ): Session? = if (savedEndpoint != null) reconnectSavedHelper(connecting, savedEndpoint) else null

    private suspend fun bootstrapHelperIfAvailable(
        connecting: Attempt,
        port: Int?,
        allowAuthorizationPrompt: Boolean,
    ): Result<Session, String> {
        if (port == null && !isAdbConnected()) return Result.Failure("Android debugging disconnected.")
        return bootstrapHelper(connecting, port, allowAuthorizationPrompt)
    }

    private suspend fun activateHelperSession(
        caller: CoroutineContext,
        connecting: Attempt,
        active: Session,
    ): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        if (!acceptConnectedSession(caller, connecting, active)) {
            return Result.Failure("Android debugging setup was cancelled.")
        }
        scope.launch { read(active) }
        scope.launch { write(active) }
        return Result.Success(Unit)
    }

    private fun acceptConnectedSession(caller: CoroutineContext, connecting: Attempt, active: Session): Boolean =
        lock.withLock {
            caller.ensureActive()
            if (attempt !== connecting) return false
            connecting.release(active.socket)
            attempt = null
            session = active
            active.generation = current.generation + 1
            publish(AdbTransportStatus.Connected(active.generation, AdbAuthorization.Accepted))
            true
        }

    private suspend fun mapStartHelperFailure(error: Exception): Result<Unit, String> =
        if (error is CancellationException) mapCancelledStartFailure(error)
        else Result.Failure(startHelperErrorMessage(error))

    private suspend fun mapCancelledStartFailure(error: CancellationException): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        return Result.Failure(cancelledStartMessage(error))
    }

    private fun cancelledStartMessage(error: CancellationException): String =
        if (error is TimeoutCancellationException) "Android debugging connection timed out."
        else "Android debugging setup was cancelled."

    private fun startHelperErrorMessage(error: Exception): String =
        error.message ?: "Android debugging connection failed."

    private fun finishConnectingAttempt(connecting: Attempt, cancelHook: DisposableHandle?) {
        cancelHook?.dispose()
        lock.withLock {
            if (attempt === connecting) {
                attempt = null
                publish(AdbTransportStatus.Disconnected(current.generation, current.authorization))
            }
        }
        connecting.close()
    }

    private fun closeIfUnadopted(connected: Session) {
        if (lock.withLock { session !== connected }) connected.close()
    }

    private suspend fun bootstrapHelper(connecting: Attempt, port: Int?, allowAuthorizationPrompt: Boolean): Result<Session, String> {
        val manager = connectAdbForBootstrap(connecting, port, allowAuthorizationPrompt).getOrElse { return Result.Failure(it) }
        clearPairingRequiredIfNeeded(connecting)
        return launchAndHandshakeHelper(connecting, manager)
    }

    private suspend fun connectAdbForBootstrap(
        connecting: Attempt,
        port: Int?,
        allowAuthorizationPrompt: Boolean,
    ): Result<Manager, String> = try {
        connectAdb(port, allowAuthorizationPrompt)
    } catch (_: AdbAuthenticationFailedException) {
        pairingRequired(connecting)
    } catch (_: AdbPairingRequiredException) {
        pairingRequired(connecting)
    }

    private fun clearPairingRequiredIfNeeded(connecting: Attempt) {
        lock.withLock {
            val previous = current
            if (attempt === connecting && previous.authorization == AdbAuthorization.PairingRequired) {
                publish(AdbTransportStatus.Connecting(previous.generation, AdbAuthorization.Unknown))
            }
        }
    }

    private suspend fun launchAndHandshakeHelper(connecting: Attempt, manager: Manager): Result<Session, String> {
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        connecting.own(listener)
        listener.soTimeout = 15_000
        val secret = generateHelperSecret()
        val command = buildHelperLaunchCommand(listener.localPort, secret)
        val bootstrap = runInterruptible { manager.openStream(command).also(connecting::own) }
        val socket = runInterruptible { listener.accept() }
        connecting.own(socket)
        socket.soTimeout = 10_000
        val reader = authenticateAndAwaitReady(socket, secret).getOrElse { return Result.Failure(it) }
        runInterruptible {
            bootstrap.openOutputStream().write(10)
            readBootstrapCompletion({ bootstrap.isClosed }) { bootstrap.openInputStream().read() }
        }.getOrElse { return Result.Failure(it) }
        bootstrap.close()
        listener.close()
        return Result.Success(Session(socket, reader))
    }

    private fun generateHelperSecret(): String =
        ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun buildHelperLaunchCommand(localPort: Int, secret: String): String {
        val source = "'" + context.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
        return "shell:CLASSPATH=$source nohup setsid app_process /system/bin com.zoffl.mybot.service.device.HiddenAppServer ${context.packageName} --callback $localPort $secret </dev/null >/dev/null 2>&1 & read -r ready"
    }

    private suspend fun authenticateAndAwaitReady(socket: Socket, secret: String): Result<BufferedReader, String> {
        authenticateHelper(socket, secret, dispatchers.io).getOrElse { return Result.Failure(it) }
        val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
        val event = readHelperReadyEvent(reader).getOrElse { return Result.Failure(it) }
        saveHelperEndpoint(event)
        socket.soTimeout = 0
        return Result.Success(reader)
    }

    private suspend fun readHelperReadyEvent(reader: BufferedReader): Result<WireHelperReadyEvent, String> {
        val ready = readHelperReadyLine(reader).getOrElse { return Result.Failure(it) }
        return parseHelperReadyEvent(ready)
    }

    private suspend fun readHelperReadyLine(reader: BufferedReader): Result<String, String> {
        val line = readBoundedLine(reader, 1_048_576, DeviceError("adb_failed", "Android debugging response is too large."), dispatchers.io)
            .getOrElse { return Result.Failure(it.message) }
            ?: return Result.Failure("The Android debugging helper stopped.")
        return Result.Success(line)
    }

    private fun parseHelperReadyEvent(ready: String): Result<WireHelperReadyEvent, String> {
        val event = appJson.decodeFromString<WireHelperReadyEvent>(ready)
        if (event.event != "ready") return Result.Failure(helperReadyErrorMessage(event))
        return Result.Success(event)
    }

    private fun helperReadyErrorMessage(event: WireHelperReadyEvent): String =
        event.message ?: "The Android debugging helper did not start."

    private fun readBootstrapCompletion(isClosed: () -> Boolean, drain: () -> Unit): Result<Unit, String> = try {
        drain()
        Result.Success(Unit)
    } catch (error: IOException) {
        handleBootstrapDrainError(isClosed, error)
    }

    private fun handleBootstrapDrainError(isClosed: () -> Boolean, error: IOException): Result<Unit, String> =
        if (isClosed()) Result.Success(Unit) else Result.Failure(bootstrapErrorMessage(error))

    private fun bootstrapErrorMessage(error: IOException): String =
        error.message ?: "Could not complete Android debugging bootstrap."

    private suspend fun connectAdb(port: Int?, allowAuthorizationPrompt: Boolean): Result<Manager, String> = adbLock.withLock {
        reuseConnectedAdbManager()?.let { return@withLock Result.Success(it) }
        if (port == null) return@withLock Result.Failure("Android debugging disconnected.")
        connectNewAdbManager(port, allowAuthorizationPrompt)
    }

    private fun reuseConnectedAdbManager(): Manager? {
        val previous = adbManager ?: return null
        return checkConnectedAdbManager(previous)
    }

    private fun checkConnectedAdbManager(previous: Manager): Manager? {
        if (previous.isConnected) return previous
        disconnectManagerQuietly(previous)
        adbManager = null
        return null
    }

    private suspend fun connectNewAdbManager(port: Int, allowAuthorizationPrompt: Boolean): Result<Manager, String> {
        val identity = identityStore.load().getOrElse { return Result.Failure(it) }
        val manager = Manager(identity).apply { isThrowOnUnauthorised = !allowAuthorizationPrompt }
        return try {
            if (runInterruptible { manager.connect("127.0.0.1", port) }) Result.Success(manager)
            else Result.Failure("Android debugging connection failed.")
        } finally {
            finalizeAdbManagerConnection(manager)
        }
    }

    private fun finalizeAdbManagerConnection(manager: Manager) {
        if (manager.isConnected) adbManager = manager
        else disconnectManagerQuietly(manager)
    }

    private fun disconnectManagerQuietly(manager: Manager) {
        captureResult({}) { manager.disconnect() }.handleFailure { }
    }

    private fun pairingRequired(connecting: Attempt): Result.Failure<String> {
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
        val active = enqueuePendingRequest(id, owner, operation, targetGeneration, replies, encoded)
            .getOrElse { return@withContext Result.Failure(it) }
        awaitRpcReply(active, id, replies)
    }

    private fun <T> encodeAdbRequest(
        id: String,
        owner: String,
        operation: String,
        serializer: KSerializer<T>,
        args: T,
    ): Result<ByteArray, DeviceError> {
        val encoded = appJson.encodeToString(
            WireAdbRequest.serializer(serializer),
            WireAdbRequest(id, owner, operation, args),
        ).toByteArray(Charsets.UTF_8)
        if (encoded.size > 1_048_576) {
            return Result.Failure(DeviceError("invalid_arguments", "Hidden request is too large."))
        }
        return Result.Success(encoded)
    }

    private fun enqueuePendingRequest(
        id: String,
        owner: String,
        operation: String,
        targetGeneration: Long?,
        replies: Channel<Result<String, DeviceError>>,
        encoded: ByteArray,
    ): Result<Session, DeviceError> = lock.withLock {
        val activeSession = session ?: return Result.Failure(disconnected())
        if (activeSession.pending.size >= 32) {
            return Result.Failure(DeviceError("busy", "Too many pending phone commands."))
        }
        activeSession.pending[id] = Pending(owner, operation, targetGeneration, replies, encoded)
        activeSession.outgoing.trySend(Unit)
        Result.Success(activeSession)
    }

    private suspend fun awaitRpcReply(
        active: Session,
        id: String,
        replies: Channel<Result<String, DeviceError>>,
    ): Result<String, DeviceError> = try {
        withTimeout(30_000L) { replies.receive() }
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Result.Failure(DeviceError("adb_timeout", "Android debugging command timed out."))
    } finally {
        finishPendingRequest(active, id, replies)
    }

    private fun finishPendingRequest(
        active: Session,
        id: String,
        replies: Channel<Result<String, DeviceError>>,
    ) {
        lock.withLock {
            val pending = active.pending.remove(id)
            if (pending != null) cancelDispatchedRequestLocked(active, id, pending)
        }
        replies.close()
    }

    private fun cancelDispatchedRequestLocked(active: Session, id: String, pending: Pending) {
        if (pending.frame == null) enqueueCancellationIfActiveLocked(active, id)
    }

    private fun enqueueCancellationIfActiveLocked(active: Session, id: String) {
        if (session === active) {
            active.cancelled.add(id)
            active.outgoing.trySend(Unit)
        }
    }

    private suspend fun write(active: Session) {
        try {
            for (signal in active.outgoing) {
                while (true) {
                    val frame = lock.withLock { if (session === active) active.nextFrame() else null } ?: break
                    active.write(frame)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        } finally {
            retire(active)
        }
    }

    private fun closeSession(expectedGeneration: Long?, unsolicited: Boolean): Boolean {
        val retired = detachActiveSession(expectedGeneration, unsolicited) ?: return false
        retired.first?.close()
        retired.second?.close()
        return true
    }

    private fun detachActiveSession(expectedGeneration: Long?, unsolicited: Boolean): Pair<Session?, Attempt?>? =
        lock.withLock {
            val previous = current
            if (isGenerationMismatch(expectedGeneration, previous.generation)) return null
            val oldSession = session
            val oldAttempt = attempt
            session = null
            attempt = null
            val auth = if (expectedGeneration == null) AdbAuthorization.Unknown else previous.authorization
            publish(AdbTransportStatus.Disconnected(previous.generation + 1, auth), disconnected = unsolicited)
            failPendingRequests(oldSession)
            oldSession to oldAttempt
        }

    private fun isGenerationMismatch(expectedGeneration: Long?, currentGeneration: Long): Boolean =
        expectedGeneration != null && expectedGeneration != currentGeneration

    private fun failPendingRequests(oldSession: Session?) {
        if (oldSession == null) return
        val error = Result.Failure(disconnected())
        for (pending in oldSession.pending.values) {
            pending.replies.trySend(error)
            pending.replies.close()
        }
        oldSession.pending.clear()
    }

    private fun retire(active: Session) {
        if (lock.withLock { session !== active }) return
        closeSession(expectedGeneration = active.generation, unsolicited = true)
    }

    private suspend fun read(active: Session) {
        try {
            readLoop(active)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        } finally {
            retire(active)
        }
    }

    private suspend fun readLoop(active: Session) {
        while (stepRead(active)) {
        }
    }

    private suspend fun stepRead(active: Session): Boolean = when (
        val result = readBoundedLine(active.reader, 16_777_216, DeviceError("adb_failed", "Android debugging response is too large."), dispatchers.io)
    ) {
        is Result.Failure -> true
        is Result.Success -> handleReadLine(active, result.value)
    }

    private fun handleReadLine(active: Session, line: String?): Boolean {
        if (line == null) return false
        return handleIncomingLine(active, line)
    }

    private fun handleIncomingLine(active: Session, line: String): Boolean {
        val value = decodeIncomingEvent(line) ?: return true
        return lock.withLock {
            if (session !== active) return false
            dispatchIncomingEvent(active, value, line)
            true
        }
    }

    private fun decodeIncomingEvent(line: String): WireHelperIncomingEvent? = try {
        appJson.decodeFromString<WireHelperIncomingEvent>(line)
    } catch (_: SerializationException) {
        null
    }

    private val incomingEventHandlers: Map<String, (Session, WireHelperIncomingEvent) -> Unit> = mapOf(
        "takeover" to ::emitTakeoverEvent,
        "preview-inactive" to { active, _ -> mutablePreviewEvents.tryEmit(AdbPreviewEvent.Inactive(active.generation)) },
        "preview-active" to ::emitPreviewActiveEvent,
    )

    private fun dispatchIncomingEvent(active: Session, value: WireHelperIncomingEvent, line: String) {
        val event = value.event
        if (event != null) dispatchNamedIncomingEvent(active, event, value, line)
        else deliverPendingReply(active, value.id, line)
    }

    private fun dispatchNamedIncomingEvent(
        active: Session,
        event: String,
        value: WireHelperIncomingEvent,
        line: String,
    ) {
        val handler = incomingEventHandlers[event]
        if (handler != null) handler(active, value) else deliverPendingReply(active, value.id, line)
    }

    private fun emitTakeoverEvent(active: Session, value: WireHelperIncomingEvent) {
        val owner = value.owner ?: return
        emitTakeoverForOwner(active, owner, value.generation)
    }

    private fun emitTakeoverForOwner(active: Session, owner: String, generation: Long?) {
        if (generation != null) {
            mutableEvents.tryEmit(AdbTransportEvent.TargetTakenOver(owner, active.generation, generation))
        }
    }

    private fun emitPreviewActiveEvent(active: Session, value: WireHelperIncomingEvent) {
        val width = positiveDimension(value.width) ?: return
        emitPreviewActiveWithWidth(active, width, value.height)
    }

    private fun emitPreviewActiveWithWidth(active: Session, width: Int, rawHeight: Int?) {
        val height = positiveDimension(rawHeight) ?: return
        mutablePreviewEvents.tryEmit(AdbPreviewEvent.Active(active.generation, width, height))
    }

    private fun positiveDimension(value: Int?): Int? {
        if (value == null) return null
        return positiveIntOrNull(value)
    }

    private fun positiveIntOrNull(value: Int): Int? =
        if (value > 0) value else null

    private fun deliverPendingReply(active: Session, id: String?, line: String) {
        val pending = active.pending.remove(id) ?: return
        val result = decodeAdbReply(line)
        emitReplyTakeoverIfNeeded(active, pending, result)
        pending.replies.trySend(result)
        pending.replies.close()
    }

    private fun emitReplyTakeoverIfNeeded(active: Session, pending: Pending, result: Result<String, DeviceError>) {
        if (result is Result.Failure && result.error.code == "user_takeover" && pending.targetGeneration != null) {
            mutableEvents.tryEmit(AdbTransportEvent.TargetTakenOver(pending.owner, active.generation, pending.targetGeneration))
        }
    }

    private fun publish(next: AdbTransportStatus, disconnected: Boolean = false) {
        current = next
        mutableEvents.tryEmit(AdbTransportEvent.StatusChanged(next, disconnected))
    }

    private fun disconnected() = DeviceError("adb_disconnected", "Android debugging disconnected.")

    private fun decodeGeometry(source: String): Result<HiddenDisplayGeometry, DeviceError> {
        val result = decodeGeometryPayload(source).getOrElse { return Result.Failure(it) }
            ?: return missingGeometryFailure()
        return buildDisplayGeometry(result)
    }

    private fun decodeGeometryPayload(source: String): Result<WireDisplayGeometryResult?, DeviceError> =
        captureResult({ missingGeometryFailure().error }) {
            appJson.decodeFromString<WireAdbResultEnvelope<WireDisplayGeometryResult>>(source).result
        }

    private fun buildDisplayGeometry(result: WireDisplayGeometryResult): Result<HiddenDisplayGeometry, DeviceError> {
        val displayId = result.displayId ?: return missingGeometryFailure()
        return buildDisplayGeometryWithId(displayId, result)
    }

    private fun buildDisplayGeometryWithId(
        displayId: Int,
        result: WireDisplayGeometryResult,
    ): Result<HiddenDisplayGeometry, DeviceError> {
        val rotation = result.rotation ?: return missingGeometryFailure()
        return buildDisplayGeometryWithRotation(displayId, rotation, result)
    }

    private fun buildDisplayGeometryWithRotation(
        displayId: Int,
        rotation: Int,
        result: WireDisplayGeometryResult,
    ): Result<HiddenDisplayGeometry, DeviceError> {
        val width = result.screenWidth ?: return missingGeometryFailure()
        return buildDisplayGeometryWithWidth(displayId, rotation, width, result)
    }

    private fun buildDisplayGeometryWithWidth(
        displayId: Int,
        rotation: Int,
        width: Int,
        result: WireDisplayGeometryResult,
    ): Result<HiddenDisplayGeometry, DeviceError> {
        val height = result.screenHeight ?: return missingGeometryFailure()
        return Result.Success(HiddenDisplayGeometry(displayId, rotation, width, height))
    }

    private fun missingGeometryFailure(): Result.Failure<DeviceError> =
        Result.Failure(DeviceError("adb_failed", "Android did not return display geometry"))

    private fun decodeLaunchReply(source: String): Result<HiddenDisplayLaunch, DeviceError> {
        val generation = validateHiddenLaunchEnvelope(source).getOrElse { return Result.Failure(it) }
        val geom = decodeGeometry(source).getOrElse { return Result.Failure(it) }
        val taskId = captureResult({ -1 }) {
            appJson.decodeFromString<WireAdbResultEnvelope<WireLaunchTaskIdResult>>(source).result?.taskId ?: -1
        }.getOrElse { -1 }
        return Result.Success(HiddenDisplayLaunch(geom, taskId, true, generation))
    }

    private fun decodeCaptureReply(source: String): Result<HiddenCaptureResult, DeviceError> {
        val geom = decodeGeometry(source).getOrElse { return Result.Failure(it) }
        val result = decodeCapturePayload(source).getOrElse { return Result.Failure(it) }
        return buildCaptureResult(geom, result)
    }

    private fun decodeCapturePayload(source: String): Result<WireCaptureResult, DeviceError> {
        val payload = captureResult({ missingGeometryFailure().error }) {
            appJson.decodeFromString<WireAdbResultEnvelope<WireCaptureResult>>(source).result
        }.getOrElse { return Result.Failure(it) }
        return if (payload != null) Result.Success(payload) else missingGeometryFailure()
    }

    private fun buildCaptureResult(
        geom: HiddenDisplayGeometry,
        result: WireCaptureResult,
    ): Result<HiddenCaptureResult, DeviceError> {
        val width = result.width ?: return missingGeometryFailure()
        return buildCaptureResultWithWidth(geom, width, result)
    }

    private fun buildCaptureResultWithWidth(
        geom: HiddenDisplayGeometry,
        width: Int,
        result: WireCaptureResult,
    ): Result<HiddenCaptureResult, DeviceError> {
        val height = result.height ?: return missingGeometryFailure()
        return buildCaptureResultWithSize(geom, width, height, result)
    }

    private fun buildCaptureResultWithSize(
        geom: HiddenDisplayGeometry,
        width: Int,
        height: Int,
        result: WireCaptureResult,
    ): Result<HiddenCaptureResult, DeviceError> {
        val png = result.png ?: return Result.Failure(DeviceError("screenshot_failed", "Unreadable screenshot"))
        return Result.Success(HiddenCaptureResult(geom, width, height, png))
    }

    private fun decodeAppsReply(source: String): Result<List<InstalledApp>, DeviceError> =
        captureResult(::appsDecodeError) {
            mapWireAppsResult(appJson.decodeFromString<WireAdbResultEnvelope<WireAppsResult>>(source).result)
        }

    private fun appsDecodeError(error: Exception): DeviceError =
        DeviceError("apps_failed", error.message ?: "Could not read installed apps.")

    private fun mapWireAppsResult(result: WireAppsResult?): List<InstalledApp> {
        if (result == null) return emptyList()
        return mapInstalledApps(result.apps)
    }

    private fun mapInstalledApps(apps: List<WireInstalledApp>): List<InstalledApp> =
        apps.map(::toInstalledApp)

    private fun toInstalledApp(app: WireInstalledApp): InstalledApp =
        InstalledApp(app.name, app.packageName, app.launchers.map(::toInstalledAppLauncher))

    private fun toInstalledAppLauncher(launcher: WireAppLauncher): InstalledAppLauncher =
        InstalledAppLauncher(launcher.name, launcher.component)

    private suspend fun reconnectSavedHelper(connecting: Attempt, endpoint: HelperReconnectEndpoint): Session? {
        val connected = connectSavedEndpoint(endpoint, connectTimeoutMs = 2_000, readTimeoutMs = 10_000, owner = connecting)
        if (connected == null) {
            clearHelperEndpointIfOpen(connecting)
            return null
        }
        return adoptReconnectedHelper(connecting, connected)
    }

    private fun clearHelperEndpointIfOpen(connecting: Attempt) {
        if (!connecting.isClosed()) clearHelperEndpoint()
    }

    private suspend fun adoptReconnectedHelper(
        connecting: Attempt,
        connected: Triple<Socket, BufferedReader, WireHelperReadyEvent>,
    ): Session? {
        val (socket, reader, event) = connected
        var adopted: Session? = null
        return try {
            adopted = verifyAndAdoptReconnectedHelper(socket, reader, event)
            adopted
        } finally {
            releaseSocketIfNull(adopted, connecting, socket)
        }
    }

    private suspend fun verifyAndAdoptReconnectedHelper(
        socket: Socket,
        reader: BufferedReader,
        event: WireHelperReadyEvent,
    ): Session? {
        if (isHelperSourceDirMismatch(event.sourceDir)) {
            shutdownMismatchedHelper(socket, reader)
            return null
        }
        socket.soTimeout = 0
        return Session(socket, reader)
    }

    private suspend fun shutdownMismatchedHelper(socket: Socket, reader: BufferedReader) {
        requestHelperShutdown(socket, reader)
        clearHelperEndpoint()
    }

    private fun isHelperSourceDirMismatch(sourceDir: String?): Boolean {
        if (sourceDir == null) return false
        return isNonNullSourceDirMismatch(sourceDir)
    }

    private fun isNonNullSourceDirMismatch(readySourceDir: String): Boolean {
        if (readySourceDir.isEmpty()) return false
        return differsFromCurrentSourceDir(readySourceDir)
    }

    private fun differsFromCurrentSourceDir(readySourceDir: String): Boolean {
        val expectedSourceDir = currentSourceDir()
        if (expectedSourceDir.isEmpty()) return false
        return isDifferentString(readySourceDir, expectedSourceDir)
    }

    private fun isDifferentString(first: String, second: String): Boolean = first != second

    private fun releaseSocketIfNull(value: Any?, owner: Attempt?, socket: Socket) {
        if (value == null) releaseAndCloseSocket(owner, socket)
    }

    private fun releaseAndCloseSocket(owner: Attempt?, socket: Socket) {
        owner?.release(socket)
        captureResult({}) { socket.close() }.handleFailure { }
    }

    private suspend fun shutdownSavedHelper(endpoint: HelperReconnectEndpoint) {
        val connected = connectSavedEndpoint(endpoint, connectTimeoutMs = 1_000, readTimeoutMs = 1_500, owner = null) ?: return
        try {
            requestHelperShutdown(connected.first, connected.second)
        } finally {
            captureResult({}) { connected.first.close() }.handleFailure { }
        }
    }

    private suspend fun connectSavedEndpoint(
        endpoint: HelperReconnectEndpoint,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        owner: Attempt?,
    ): Triple<Socket, BufferedReader, WireHelperReadyEvent>? {
        val socket = Socket()
        var result: Triple<Socket, BufferedReader, WireHelperReadyEvent>? = null
        return try {
            result = tryHandshakeSavedEndpoint(socket, endpoint, connectTimeoutMs, readTimeoutMs, owner)
            result
        } finally {
            releaseSocketIfNull(result, owner, socket)
        }
    }

    private suspend fun tryHandshakeSavedEndpoint(
        socket: Socket,
        endpoint: HelperReconnectEndpoint,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        owner: Attempt?,
    ): Triple<Socket, BufferedReader, WireHelperReadyEvent>? = try {
        handshakeSavedEndpoint(socket, endpoint, connectTimeoutMs, readTimeoutMs, owner)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun handshakeSavedEndpoint(
        socket: Socket,
        endpoint: HelperReconnectEndpoint,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        owner: Attempt?,
    ): Triple<Socket, BufferedReader, WireHelperReadyEvent>? {
        ownSocketIfPresent(owner, socket)
        runInterruptible { socket.connect(InetSocketAddress("127.0.0.1", endpoint.port), connectTimeoutMs) }
        socket.soTimeout = readTimeoutMs
        if (authenticateHelper(socket, endpoint.secret, dispatchers.io) is Result.Failure) return null
        return awaitSavedEndpointReady(socket)
    }

    private fun ownSocketIfPresent(owner: Attempt?, socket: Socket) {
        if (owner != null) owner.own(socket)
    }

    private suspend fun awaitSavedEndpointReady(
        socket: Socket,
    ): Triple<Socket, BufferedReader, WireHelperReadyEvent>? {
        val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
        val event = readHelperReadyEvent(reader).getOrElse { return null }
        return Triple(socket, reader, event)
    }

    private suspend fun requestHelperShutdown(socket: Socket, reader: BufferedReader) {
        try {
            socket.soTimeout = 1_500
            val frame = appJson.encodeToString(
                WireAdbRequest.serializer(WireEmptyAdbArgs.serializer()),
                WireAdbRequest(UUID.randomUUID().toString(), "", "shutdown", WireEmptyAdbArgs()),
            ).toByteArray(Charsets.UTF_8)
            runInterruptible {
                val out = socket.getOutputStream()
                out.write(frame)
                out.write('\n'.code)
                out.flush()
            }
            readBoundedLine(reader, 1_048_576, DeviceError("adb_failed", "Android debugging response is too large."), dispatchers.io)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    private fun helperEndpointFile(): File? = captureResult({}) {
        context.noBackupFilesDir?.let { File(it, "adb-helper-endpoint.json") }
    }.getOrElse { null }

    private fun currentSourceDir(): String = captureResult({}) {
        readApplicationSourceDir()
    }.getOrElse { "" }

    private fun readApplicationSourceDir(): String {
        val info = context.applicationInfo ?: return ""
        return nonNullSourceDir(info.sourceDir)
    }

    private fun nonNullSourceDir(sourceDir: String?): String = sourceDir ?: ""

    private fun readHelperEndpoint(): HelperReconnectEndpoint? {
        val file = helperEndpointFile() ?: return null
        return captureResult({}) { decodeHelperEndpointFile(file) }.getOrElse { null }
    }

    private fun decodeHelperEndpointFile(file: File): HelperReconnectEndpoint? {
        val atomic = AtomicFile(file)
        if (!atomic.baseFile.exists()) return null
        val text = atomic.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
        return validatedHelperEndpoint(appJson.decodeFromString<HelperReconnectEndpoint>(text))
    }

    private fun validatedHelperEndpoint(endpoint: HelperReconnectEndpoint): HelperReconnectEndpoint? =
        if (isValidReconnectEndpoint(endpoint.port, endpoint.secret)) endpoint else null

    private fun isValidReconnectEndpoint(port: Int, secret: String): Boolean =
        port in 1..65535 && secret.length == 64

    private fun extractReconnectEndpoint(event: WireHelperReadyEvent): HelperReconnectEndpoint? {
        val port = event.reconnectPort ?: return null
        val secret = event.reconnectSecret ?: return null
        if (!isValidReconnectEndpoint(port, secret)) return null
        return HelperReconnectEndpoint(port, secret)
    }

    private fun saveHelperEndpoint(event: WireHelperReadyEvent) {
        val endpoint = extractReconnectEndpoint(event) ?: return
        val file = helperEndpointFile() ?: return
        val payload = appJson.encodeToString(endpoint).toByteArray(Charsets.UTF_8)
        AtomicFile(file).writeAtomically({ it.message ?: "Could not save helper endpoint." }) { output ->
            output.write(payload)
        }.handleFailure { }
    }

    private fun clearHelperEndpoint() {
        val file = helperEndpointFile() ?: return
        captureResult({}) { AtomicFile(file).delete() }.handleFailure { }
    }

    @Serializable
    private data class HelperReconnectEndpoint(val port: Int, val secret: String)

    @Serializable
    private data class WireAdbRequest<T>(val id: String, val owner: String, val operation: String, val args: T)

    @Serializable
    private data class WireCancelAdbRequest(val id: String, val operation: String = "cancel")

    @Serializable
    private data class WireEmptyAdbArgs(val unused: Unit? = null)

    @Serializable
    private data class WireBindOwnerArgs(val policy: String)

    @Serializable
    private data class WirePreviewArgs(val enabled: Boolean)

    @Serializable
    private data class WireVirtualScreenPolicyArgs(val alwaysOn: Boolean)

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class WireTargetArgs(@EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null)

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class WireSwipeArgs(
        val x: Float,
        val y: Float,
        val x2: Float,
        val y2: Float,
        val durationMs: Int,
        val screenWidth: Int,
        val screenHeight: Int,
        val rotation: Int,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
    )

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class WirePressArgs(
        val action: String,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
    )

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class WireTypeArgs(
        val value: String,
        val inputOwner: String,
        val inputLease: String,
        val inputDeadline: Long,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
    )

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class WireEditorActionArgs(
        val inputOwner: String,
        val inputLease: String,
        val inputDeadline: Long,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
    )

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class WireAppsArgs(@EncodeDefault(EncodeDefault.Mode.NEVER) val query: String? = null)

    @Serializable
    private data class WireUnlockScreenArgs(val kind: String, val secret: String)

    @Serializable
    private data class WireHelperReadyEvent(
        val event: String? = null,
        val message: String? = null,
        val sourceDir: String? = null,
        val reconnectPort: Int? = null,
        val reconnectSecret: String? = null,
    )

    @Serializable
    private data class WireHelperIncomingEvent(
        val event: String? = null,
        val owner: String? = null,
        val generation: Long? = null,
        val width: Int? = null,
        val height: Int? = null,
        val id: String? = null,
    )

    @Serializable
    private data class WireDisplayGeometryResult(
        val displayId: Int? = null,
        val rotation: Int? = null,
        val screenWidth: Int? = null,
        val screenHeight: Int? = null,
    )

    @Serializable
    private data class WireLaunchTaskIdResult(val taskId: Int? = null)

    @Serializable
    private data class WireCaptureResult(
        val width: Int? = null,
        val height: Int? = null,
        val png: String? = null,
    )

    @Serializable
    private data class WireAppLauncher(val name: String = "", val component: String = "")

    @Serializable
    private data class WireInstalledApp(
        val name: String = "",
        @SerialName("package") val packageName: String = "",
        val launchers: List<WireAppLauncher> = emptyList(),
    )

    @Serializable
    private data class WireAppsResult(val apps: List<WireInstalledApp> = emptyList())

    private class Pending(
        val owner: String, val operation: String, val targetGeneration: Long?,
        val replies: Channel<Result<String, DeviceError>>, var frame: ByteArray?,
    )

    private class Session(val socket: Socket, val reader: BufferedReader) : Closeable {
        var generation = 0L
        val pending = mutableMapOf<String, Pending>()
        val cancelled = mutableSetOf<String>()
        val outgoing = Channel<Unit>(Channel.CONFLATED)

        fun nextFrame(): ByteArray? =
            nextCancelFrame() ?: nextPendingFrame()

        private fun nextCancelFrame(): ByteArray? {
            val id = cancelled.firstOrNull() ?: return null
            cancelled.remove(id)
            return appJson.encodeToString(WireCancelAdbRequest(id)).toByteArray(Charsets.UTF_8)
        }

        private fun nextPendingFrame(): ByteArray? {
            for (request in pending.values) {
                val frame = takePendingFrame(request)
                if (frame != null) return frame
            }
            return null
        }

        private fun takePendingFrame(request: Pending): ByteArray? {
            val frame = request.frame ?: return null
            request.frame = null
            return frame
        }

        fun write(encoded: ByteArray) {
            val output = socket.getOutputStream()
            output.write(encoded); output.write('\n'.code); output.flush()
        }

        override fun close() {
            outgoing.close()
            captureResult({}) { socket.close() }.handleFailure { }
        }
    }

    private class Attempt : Closeable {
        private val lock = ReentrantLock()
        private val resources = mutableListOf<Closeable>()
        private var closed = false
        fun isClosed(): Boolean = lock.withLock { closed }
        fun own(resource: Closeable) = lock.withLock {
            if (closed) {
                captureResult({}) { resource.close() }.handleFailure { }
                throw CancellationException("Android debugging setup was cancelled.")
            }
            resources.add(resource)
        }
        fun release(resource: Closeable) { lock.withLock { resources.remove(resource) } }
        override fun close() {
            val owned = lock.withLock { closed = true; resources.toList().asReversed().also { resources.clear() } }
            owned.forEach { captureResult({}) { it.close() }.handleFailure { } }
        }
    }

    private class Manager(private val identity: Pair<PrivateKey, Certificate>) : AbsAdbConnectionManager() {
        init { api = Build.VERSION.SDK_INT; setTimeout(10, TimeUnit.SECONDS) }
        override fun getPrivateKey(): PrivateKey = identity.first
        override fun getCertificate(): Certificate = identity.second
        override fun getDeviceName(): String = "MyBot"
    }
}
