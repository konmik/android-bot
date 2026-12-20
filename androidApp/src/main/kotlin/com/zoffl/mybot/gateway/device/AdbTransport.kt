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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
        rpc(owner, "apps", WireAppsArgs.serializer(), WireAppsArgs(query.takeIf { it.isNotEmpty() })).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> decodeAppsReply(result.value)
            }
        }

    suspend fun unlockScreen(owner: String, kind: CredentialKind, secret: String): Result<Unit, DeviceError> =
        rpc(owner, "unlock-screen", WireUnlockScreenArgs.serializer(), WireUnlockScreenArgs(kind.name, secret)).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> validateScreenUnlockEnvelope(result.value)
            }
        }

    private suspend fun startHelper(port: Int?, allowAuthorizationPrompt: Boolean): Result<Unit, String> = withContext(dispatchers.io) {
        val savedEndpoint = readHelperEndpoint()
        if (port == null && savedEndpoint == null && !adbLock.withLock { adbManager?.isConnected == true }) {
            return@withContext Result.Failure("Android debugging disconnected.")
        }
        val caller = currentCoroutineContext()
        val connecting = Attempt()
        val retired = lock.withLock {
            caller.ensureActive()
            if (session != null) return@withContext Result.Success(Unit)
            val previous = current
            val oldAttempt = attempt
            attempt = connecting
            publish(AdbTransportStatus.Connecting(previous.generation + 1, previous.authorization))
            oldAttempt
        }
        retired?.close()
        val cancelHook = caller[Job]?.invokeOnCompletion { connecting.close() }
        var connected: Session? = null
        try {
            val active = withTimeout(30_000) {
                val reconnected = if (savedEndpoint != null) reconnectSavedHelper(connecting, savedEndpoint) else null
                if (reconnected != null) {
                    Result.Success(reconnected)
                } else if (connecting.isClosed()) {
                    Result.Failure("Android debugging setup was cancelled.")
                } else if (port == null && !adbLock.withLock { adbManager?.isConnected == true }) {
                    Result.Failure("Android debugging disconnected.")
                } else {
                    bootstrapHelper(connecting, port, allowAuthorizationPrompt)
                }
            }.getOrElse { return@withContext Result.Failure(it) }
            connected = active
            currentCoroutineContext().ensureActive()
            val accepted = lock.withLock {
                caller.ensureActive()
                if (attempt !== connecting) false else {
                    connecting.release(active.socket)
                    attempt = null
                    session = active
                    active.generation = current.generation + 1
                    publish(AdbTransportStatus.Connected(active.generation, AdbAuthorization.Accepted))
                    true
                }
            }
            if (!accepted) return@withContext Result.Failure("Android debugging setup was cancelled.")
            scope.launch { read(active) }
            scope.launch { write(active) }
            Result.Success(Unit)
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.Failure("Android debugging connection timed out.")
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.Failure("Android debugging setup was cancelled.")
        } catch (error: Exception) {
            Result.Failure(error.message ?: "Android debugging connection failed.")
        } finally {
            cancelHook?.dispose()
            lock.withLock {
                if (attempt === connecting) {
                    attempt = null
                    publish(AdbTransportStatus.Disconnected(current.generation, current.authorization))
                }
            }
            connecting.close()
            val unused = connected
            if (unused != null && lock.withLock { session !== unused }) unused.close()
        }
    }

    private suspend fun bootstrapHelper(connecting: Attempt, port: Int?, allowAuthorizationPrompt: Boolean): Result<Session, String> {
        val connectedAdb = try { connectAdb(port, allowAuthorizationPrompt) }
        catch (_: AdbAuthenticationFailedException) { return pairingRequired(connecting) }
        catch (_: AdbPairingRequiredException) { return pairingRequired(connecting) }
        val manager = connectedAdb.getOrElse { return Result.Failure(it) }
        lock.withLock {
            val previous = current
            if (attempt === connecting && previous.authorization == AdbAuthorization.PairingRequired) {
                publish(AdbTransportStatus.Connecting(previous.generation, AdbAuthorization.Unknown))
            }
        }
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        connecting.own(listener)
        listener.soTimeout = 15_000
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val source = "'" + context.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
        val command = "shell:CLASSPATH=$source nohup setsid app_process /system/bin com.zoffl.mybot.service.device.HiddenAppServer ${context.packageName} --callback ${listener.localPort} $secret </dev/null >/dev/null 2>&1 & read -r ready"
        val bootstrap = runInterruptible { manager.openStream(command).also(connecting::own) }
        val socket = runInterruptible { listener.accept() }
        connecting.own(socket)
        socket.soTimeout = 10_000
        authenticateHelper(socket, secret, dispatchers.io).getOrElse { return Result.Failure(it) }
        val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
        val ready = readBoundedLine(reader, 1_048_576, DeviceError("adb_failed", "Android debugging response is too large."), dispatchers.io)
            .getOrElse { return Result.Failure(it.message) }
            ?: return Result.Failure("The Android debugging helper stopped.")
        val event = appJson.decodeFromString<WireHelperReadyEvent>(ready)
        if (event.event != "ready") {
            return Result.Failure(event.message ?: "The Android debugging helper did not start.")
        }
        saveHelperEndpoint(event)
        socket.soTimeout = 0
        runInterruptible {
            bootstrap.openOutputStream().write(10)
            try {
                bootstrap.openInputStream().read()
                Result.Success(Unit)
            } catch (error: IOException) {
                if (bootstrap.isClosed) Result.Success(Unit)
                else Result.Failure(error.message ?: "Could not complete Android debugging bootstrap.")
            }
        }.getOrElse { return Result.Failure(it) }
        bootstrap.close()
        listener.close()
        return Result.Success(Session(socket, reader))
    }

    private suspend fun connectAdb(port: Int?, allowAuthorizationPrompt: Boolean): Result<Manager, String> = adbLock.withLock {
        adbManager?.let { previous ->
            if (previous.isConnected) return@withLock Result.Success(previous)
            captureResult({}) { previous.disconnect() }.handleFailure { }
        }
        adbManager = null
        if (port == null) return@withLock Result.Failure("Android debugging disconnected.")
        val identity = identityStore.load().getOrElse { return@withLock Result.Failure(it) }
        val manager = Manager(identity).apply { isThrowOnUnauthorised = !allowAuthorizationPrompt }
        try {
            if (runInterruptible { manager.connect("127.0.0.1", port) }) Result.Success(manager)
            else Result.Failure("Android debugging connection failed.")
        } finally {
            if (manager.isConnected) adbManager = manager
            else captureResult({}) { manager.disconnect() }.handleFailure { }
        }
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
    ): Result<String, DeviceError> =
        withContext(dispatchers.io) {
            val id = UUID.randomUUID().toString()
            val encoded = appJson.encodeToString(
                WireAdbRequest.serializer(serializer),
                WireAdbRequest(id, owner, operation, args),
            ).toByteArray(Charsets.UTF_8)
            if (encoded.size > 1_048_576) return@withContext Result.Failure(DeviceError("invalid_arguments", "Hidden request is too large."))
            val replies = Channel<Result<String, DeviceError>>(1)
            val active = lock.withLock {
                val activeSession = session ?: return@withContext Result.Failure(disconnected())
                if (activeSession.pending.size >= 32) return@withContext Result.Failure(DeviceError("busy", "Too many pending phone commands."))
                activeSession.pending[id] = Pending(owner, operation, targetGeneration, replies, encoded)
                activeSession.outgoing.trySend(Unit)
                activeSession
            }
            try {
                withTimeout(30_000L) { replies.receive() }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Result.Failure(DeviceError("adb_timeout", "Android debugging command timed out."))
            } finally {
                lock.withLock {
                    val pending = active.pending.remove(id)
                    if (pending != null && pending.frame == null && session === active) {
                        active.cancelled.add(id)
                        active.outgoing.trySend(Unit)
                    }
                }
                replies.close()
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
        val retired = lock.withLock {
            val previous = current
            if (expectedGeneration != null && expectedGeneration != previous.generation) return false
            val oldSession = session
            val oldAttempt = attempt
            session = null
            attempt = null
            val auth = if (expectedGeneration == null) AdbAuthorization.Unknown else previous.authorization
            publish(AdbTransportStatus.Disconnected(previous.generation + 1, auth), disconnected = unsolicited)
            oldSession?.pending?.values?.forEach { it.replies.trySend(Result.Failure(disconnected())); it.replies.close() }
            oldSession?.pending?.clear()
            oldSession to oldAttempt
        }
        retired.first?.close()
        retired.second?.close()
        return true
    }

    private fun retire(active: Session) {
        if (lock.withLock { session !== active }) return
        closeSession(expectedGeneration = active.generation, unsolicited = true)
    }

    private suspend fun read(active: Session) {
        try {
            while (true) {
                val line = readBoundedLine(active.reader, 16_777_216, DeviceError("adb_failed", "Android debugging response is too large."), dispatchers.io)
                    .getOrElse { continue } ?: break
                val value = try { appJson.decodeFromString<WireHelperIncomingEvent>(line) } catch (_: SerializationException) { null } ?: continue
                lock.withLock {
                    if (session !== active) return
                    when (value.event) {
                        "takeover" -> {
                            val owner = value.owner
                            val generation = value.generation
                            if (owner != null && generation != null) mutableEvents.tryEmit(AdbTransportEvent.TargetTakenOver(owner, active.generation, generation))
                        }
                        "preview-inactive" -> mutablePreviewEvents.tryEmit(AdbPreviewEvent.Inactive(active.generation))
                        "preview-active" -> {
                            val width = value.width
                            val height = value.height
                            if (width != null && height != null && width > 0 && height > 0) {
                                mutablePreviewEvents.tryEmit(AdbPreviewEvent.Active(active.generation, width, height))
                            }
                        }
                        else -> {
                            active.pending.remove(value.id)?.let { pending ->
                                val result = decodeAdbReply(line)
                                if (result is Result.Failure && result.error.code == "user_takeover" && pending.targetGeneration != null) {
                                    mutableEvents.tryEmit(AdbTransportEvent.TargetTakenOver(pending.owner, active.generation, pending.targetGeneration))
                                }
                                pending.replies.trySend(result)
                                pending.replies.close()
                            }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        } finally {
            retire(active)
        }
    }

    private fun publish(next: AdbTransportStatus, disconnected: Boolean = false) {
        current = next
        mutableEvents.tryEmit(AdbTransportEvent.StatusChanged(next, disconnected))
    }

    private fun disconnected() = DeviceError("adb_disconnected", "Android debugging disconnected.")

    private fun decodeGeometry(source: String): Result<HiddenDisplayGeometry, DeviceError> {
        val result = captureResult({ DeviceError("adb_failed", "Android did not return display geometry") }) {
            appJson.decodeFromString<WireAdbResultEnvelope<WireDisplayGeometryResult>>(source).result
        }.getOrElse { return Result.Failure(it) }
        val d = result?.displayId
        val r = result?.rotation
        val w = result?.screenWidth
        val h = result?.screenHeight
        if (d == null || r == null || w == null || h == null) {
            return Result.Failure(DeviceError("adb_failed", "Android did not return display geometry"))
        }
        return Result.Success(HiddenDisplayGeometry(d, r, w, h))
    }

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
        val result = captureResult({ DeviceError("adb_failed", "Android did not return display geometry") }) {
            appJson.decodeFromString<WireAdbResultEnvelope<WireCaptureResult>>(source).result
        }.getOrElse { return Result.Failure(it) }
        val w = result?.width ?: return Result.Failure(DeviceError("adb_failed", "Android did not return display geometry"))
        val h = result.height ?: return Result.Failure(DeviceError("adb_failed", "Android did not return display geometry"))
        val png = result.png ?: return Result.Failure(DeviceError("screenshot_failed", "Unreadable screenshot"))
        return Result.Success(HiddenCaptureResult(geom, w, h, png))
    }

    private fun decodeAppsReply(source: String): Result<List<InstalledApp>, DeviceError> =
        captureResult({ DeviceError("apps_failed", it.message ?: "Could not read installed apps.") }) {
            val result = appJson.decodeFromString<WireAdbResultEnvelope<WireAppsResult>>(source).result
            result?.apps.orEmpty().map { app ->
                InstalledApp(
                    app.name,
                    app.packageName,
                    app.launchers.map { InstalledAppLauncher(it.name, it.component) },
                )
            }
        }

    private suspend fun reconnectSavedHelper(connecting: Attempt, endpoint: HelperReconnectEndpoint): Session? {
        val connected = connectSavedEndpoint(endpoint, connectTimeoutMs = 2_000, readTimeoutMs = 10_000, owner = connecting)
            ?: run {
                if (!connecting.isClosed()) clearHelperEndpoint()
                return null
            }
        val (socket, reader, event) = connected
        var succeeded = false
        try {
            val readySourceDir = event.sourceDir.orEmpty()
            val expectedSourceDir = currentSourceDir()
            if (expectedSourceDir.isNotEmpty() && readySourceDir.isNotEmpty() && readySourceDir != expectedSourceDir) {
                requestHelperShutdown(socket, reader)
                clearHelperEndpoint()
                return null
            }
            socket.soTimeout = 0
            succeeded = true
            return Session(socket, reader)
        } finally {
            if (!succeeded) {
                connecting.release(socket)
                captureResult({}) { socket.close() }.handleFailure { }
            }
        }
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
        var handedOff = false
        try {
            owner?.own(socket)
            runInterruptible { socket.connect(InetSocketAddress("127.0.0.1", endpoint.port), connectTimeoutMs) }
            socket.soTimeout = readTimeoutMs
            if (authenticateHelper(socket, endpoint.secret, dispatchers.io) is Result.Failure) return null
            val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
            val ready = readBoundedLine(reader, 1_048_576, DeviceError("adb_failed", "Android debugging response is too large."), dispatchers.io)
                .getOrElse { return null } ?: return null
            val event = appJson.decodeFromString<WireHelperReadyEvent>(ready)
            if (event.event != "ready") return null
            handedOff = true
            return Triple(socket, reader, event)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        } finally {
            if (!handedOff) {
                owner?.release(socket)
                captureResult({}) { socket.close() }.handleFailure { }
            }
        }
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
        context.applicationInfo?.sourceDir.orEmpty()
    }.getOrElse { "" }

    private fun readHelperEndpoint(): HelperReconnectEndpoint? {
        val file = helperEndpointFile() ?: return null
        return captureResult({}) {
            val atomic = AtomicFile(file)
            if (!atomic.baseFile.exists()) return null
            val text = atomic.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
            val endpoint = appJson.decodeFromString<HelperReconnectEndpoint>(text)
            if (endpoint.port !in 1..65535 || endpoint.secret.length != 64) return null
            endpoint
        }.getOrElse { null }
    }

    private fun saveHelperEndpoint(event: WireHelperReadyEvent) {
        val port = event.reconnectPort ?: return
        val secret = event.reconnectSecret ?: return
        if (port !in 1..65535 || secret.length != 64) return
        val file = helperEndpointFile() ?: return
        val payload = appJson.encodeToString(HelperReconnectEndpoint(port, secret)).toByteArray(Charsets.UTF_8)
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

        fun nextFrame(): ByteArray? {
            cancelled.firstOrNull()?.let { id ->
                cancelled.remove(id)
                return appJson.encodeToString(WireCancelAdbRequest(id)).toByteArray(Charsets.UTF_8)
            }
            return pending.values.firstNotNullOfOrNull { request -> request.frame?.also { request.frame = null } }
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
