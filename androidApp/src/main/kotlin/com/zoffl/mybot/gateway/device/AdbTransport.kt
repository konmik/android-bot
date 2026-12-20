package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.AppDispatchers
import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.util.Result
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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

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
                    withTimeout(1_500L) { rpc("", "shutdown") }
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
        rpc(owner, "bind-owner", buildJsonObject { put("policy", policy.name) }).map {}

    suspend fun clearTarget(owner: String): Result<Unit, DeviceError> = rpc(owner, "clear").map {}

    suspend fun setPreviewEnabled(enabled: Boolean): Result<Unit, DeviceError> =
        rpc("", "preview", buildJsonObject { put("enabled", enabled) }).map {}

    suspend fun setVirtualScreenAlwaysOn(enabled: Boolean): Result<Unit, DeviceError> =
        rpc("", "virtual-screen-policy", buildJsonObject { put("alwaysOn", enabled) }).map {}

    suspend fun launchHidden(owner: String, spec: IntentLaunchSpec): Result<HiddenDisplayLaunch, DeviceError> =
        rpc(owner, "launch", encodeIntentSpec(spec)).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> decodeLaunchReply(result.value)
            }
        }

    suspend fun launchVisible(owner: String, spec: IntentLaunchSpec): Result<Unit, DeviceError> =
        rpc(owner, "visible-launch", encodeIntentSpec(spec)).map {}

    suspend fun displayGeometry(owner: String, targetGeneration: Long? = null): Result<HiddenDisplayGeometry, DeviceError> =
        rpc(owner, "display", targetArgs(targetGeneration)).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> decodeGeometry(result.value)
            }
        }

    suspend fun capture(owner: String, targetGeneration: Long? = null): Result<HiddenCaptureResult, DeviceError> =
        rpc(owner, "capture", targetArgs(targetGeneration)).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> decodeCaptureReply(result.value)
            }
        }

    suspend fun swipe(
        owner: String, operation: String, x: Float, y: Float, x2: Float, y2: Float, durationMs: Int,
        geometry: HiddenDisplayGeometry, targetGeneration: Long? = null,
    ): Result<Unit, DeviceError> = rpc(owner, operation, buildJsonObject {
        put("x", x); put("y", y); put("x2", x2); put("y2", y2); put("durationMs", durationMs)
        put("screenWidth", geometry.screenWidth); put("screenHeight", geometry.screenHeight); put("rotation", geometry.rotation)
        targetGeneration?.let { put("targetGeneration", it) }
    }).map {}

    suspend fun press(owner: String, action: String, targetGeneration: Long? = null): Result<Unit, DeviceError> =
        rpc(owner, "press", buildJsonObject {
            put("action", action)
            targetGeneration?.let { put("targetGeneration", it) }
        }).map {}

    suspend fun typeText(owner: String, leaseToken: String, leaseDeadline: Long, value: String, targetGeneration: Long? = null): Result<Unit, DeviceError> =
        rpc(owner, "type", buildJsonObject {
            put("value", value); put("inputOwner", owner); put("inputLease", leaseToken); put("inputDeadline", leaseDeadline)
            targetGeneration?.let { put("targetGeneration", it) }
        }).map {}

    suspend fun editorAction(owner: String, leaseToken: String, leaseDeadline: Long, targetGeneration: Long? = null): Result<Unit, DeviceError> =
        rpc(owner, "editor-action", buildJsonObject {
            put("inputOwner", owner); put("inputLease", leaseToken); put("inputDeadline", leaseDeadline)
            targetGeneration?.let { put("targetGeneration", it) }
        }).map {}

    suspend fun apps(owner: String, query: String): Result<List<InstalledApp>, DeviceError> =
        rpc(owner, "apps", buildJsonObject { if (query.isNotEmpty()) put("query", query) }).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> decodeAppsReply(result.value)
            }
        }

    suspend fun unlockScreen(owner: String, kind: CredentialKind, secret: String): Result<Unit, DeviceError> =
        rpc(owner, "unlock-screen", buildJsonObject { put("kind", kind.name); put("secret", secret) }).let { result ->
            when (result) {
                is Result.Failure -> result
                is Result.Success -> validateScreenUnlockReply(result.value)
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
        val event = Json.parseToJsonElement(ready).jsonObject
        if (event["event"]?.jsonPrimitive?.contentOrNull != "ready") {
            return Result.Failure(event["message"]?.jsonPrimitive?.contentOrNull ?: "The Android debugging helper did not start.")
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

    private suspend fun rpc(owner: String, operation: String, args: JsonObject = buildJsonObject {}): Result<JsonObject, DeviceError> =
        withContext(dispatchers.io) {
            val id = UUID.randomUUID().toString()
            val encoded = buildJsonObject {
                put("id", id); put("owner", owner); put("operation", operation); put("args", args)
            }.toString().toByteArray(Charsets.UTF_8)
            if (encoded.size > 1_048_576) return@withContext Result.Failure(DeviceError("invalid_arguments", "Hidden request is too large."))
            val replies = Channel<Result<JsonObject, DeviceError>>(1)
            val active = lock.withLock {
                val activeSession = session ?: return@withContext Result.Failure(disconnected())
                if (activeSession.pending.size >= 32) return@withContext Result.Failure(DeviceError("busy", "Too many pending phone commands."))
                activeSession.pending[id] = Pending(owner, operation, (args["targetGeneration"] as? JsonPrimitive)?.longOrNull, replies, encoded)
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
                val value = try { Json.parseToJsonElement(line) as? JsonObject } catch (_: SerializationException) { null } ?: continue
                lock.withLock {
                    if (session !== active) return
                    when ((value["event"] as? JsonPrimitive)?.contentOrNull) {
                        "takeover" -> {
                            val owner = (value["owner"] as? JsonPrimitive)?.contentOrNull
                            val generation = (value["generation"] as? JsonPrimitive)?.longOrNull
                            if (owner != null && generation != null) mutableEvents.tryEmit(AdbTransportEvent.TargetTakenOver(owner, active.generation, generation))
                        }
                        "preview-inactive" -> mutablePreviewEvents.tryEmit(AdbPreviewEvent.Inactive(active.generation))
                        "preview-active" -> {
                            val width = (value["width"] as? JsonPrimitive)?.intOrNull
                            val height = (value["height"] as? JsonPrimitive)?.intOrNull
                            if (width != null && height != null && width > 0 && height > 0) {
                                mutablePreviewEvents.tryEmit(AdbPreviewEvent.Active(active.generation, width, height))
                            }
                        }
                        else -> {
                            val id = (value["id"] as? JsonPrimitive)?.contentOrNull
                            active.pending.remove(id)?.let { pending ->
                                val result = decodeAdbReply(value)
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

    private fun targetArgs(targetGeneration: Long?): JsonObject = buildJsonObject {
        targetGeneration?.let { put("targetGeneration", it) }
    }

    private fun decodeGeometry(obj: JsonObject): Result<HiddenDisplayGeometry, DeviceError> {
        val d = (obj["displayId"] as? JsonPrimitive)?.intOrNull
        val r = (obj["rotation"] as? JsonPrimitive)?.intOrNull
        val w = (obj["screenWidth"] as? JsonPrimitive)?.intOrNull
        val h = (obj["screenHeight"] as? JsonPrimitive)?.intOrNull
        if (d == null || r == null || w == null || h == null) {
            return Result.Failure(DeviceError("adb_failed", "Android did not return display geometry"))
        }
        return Result.Success(HiddenDisplayGeometry(d, r, w, h))
    }

    private fun decodeLaunchReply(obj: JsonObject): Result<HiddenDisplayLaunch, DeviceError> {
        val generation = validateHiddenLaunchReply(obj).getOrElse { return Result.Failure(it) }
        val geom = decodeGeometry(obj).getOrElse { return Result.Failure(it) }
        val taskId = (obj["taskId"] as? JsonPrimitive)?.intOrNull ?: -1
        return Result.Success(HiddenDisplayLaunch(geom, taskId, true, generation))
    }

    private fun decodeCaptureReply(obj: JsonObject): Result<HiddenCaptureResult, DeviceError> {
        val geom = decodeGeometry(obj).getOrElse { return Result.Failure(it) }
        val w = (obj["width"] as? JsonPrimitive)?.intOrNull ?: return Result.Failure(DeviceError("adb_failed", "Android did not return display geometry"))
        val h = (obj["height"] as? JsonPrimitive)?.intOrNull ?: return Result.Failure(DeviceError("adb_failed", "Android did not return display geometry"))
        val png = (obj["png"] as? JsonPrimitive)?.contentOrNull ?: return Result.Failure(DeviceError("screenshot_failed", "Unreadable screenshot"))
        return Result.Success(HiddenCaptureResult(geom, w, h, png))
    }

    private fun decodeAppsReply(obj: JsonObject): Result<List<InstalledApp>, DeviceError> = captureResult({ DeviceError("apps_failed", it.message ?: "Could not read installed apps.") }) {
        obj["apps"]?.jsonArray.orEmpty().map { item ->
            val a = item.jsonObject
            InstalledApp(
                a["name"]?.jsonPrimitive?.content.orEmpty(),
                a["package"]?.jsonPrimitive?.content.orEmpty(),
                a["launchers"]?.jsonArray.orEmpty().map { l ->
                    val lo = l.jsonObject
                    InstalledAppLauncher(lo["name"]?.jsonPrimitive?.content.orEmpty(), lo["component"]?.jsonPrimitive?.content.orEmpty())
                },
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
            val readySourceDir = event["sourceDir"]?.jsonPrimitive?.contentOrNull.orEmpty()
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
    ): Triple<Socket, BufferedReader, JsonObject>? {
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
            val event = Json.parseToJsonElement(ready).jsonObject
            if (event["event"]?.jsonPrimitive?.contentOrNull != "ready") return null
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
            val frame = buildJsonObject {
                put("id", UUID.randomUUID().toString())
                put("owner", "")
                put("operation", "shutdown")
                put("args", buildJsonObject {})
            }.toString().toByteArray(Charsets.UTF_8)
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
            val obj = Json.parseToJsonElement(text).jsonObject
            val port = obj["port"]?.jsonPrimitive?.intOrNull ?: return null
            val secret = obj["secret"]?.jsonPrimitive?.contentOrNull ?: return null
            if (port !in 1..65535 || secret.length != 64) return null
            HelperReconnectEndpoint(port, secret)
        }.getOrElse { null }
    }

    private fun saveHelperEndpoint(event: JsonObject) {
        val port = event["reconnectPort"]?.jsonPrimitive?.intOrNull ?: return
        val secret = event["reconnectSecret"]?.jsonPrimitive?.contentOrNull ?: return
        if (port !in 1..65535 || secret.length != 64) return
        val file = helperEndpointFile() ?: return
        val payload = buildJsonObject {
            put("port", port)
            put("secret", secret)
        }.toString().toByteArray(Charsets.UTF_8)
        AtomicFile(file).writeAtomically({ it.message ?: "Could not save helper endpoint." }) { output ->
            output.write(payload)
        }.handleFailure { }
    }

    private fun clearHelperEndpoint() {
        val file = helperEndpointFile() ?: return
        captureResult({}) { AtomicFile(file).delete() }.handleFailure { }
    }

    private data class HelperReconnectEndpoint(val port: Int, val secret: String)

    private class Pending(
        val owner: String, val operation: String, val targetGeneration: Long?,
        val replies: Channel<Result<JsonObject, DeviceError>>, var frame: ByteArray?,
    )

    private class Session(val socket: Socket, val reader: BufferedReader) : Closeable {
        var generation = 0L
        val pending = mutableMapOf<String, Pending>()
        val cancelled = mutableSetOf<String>()
        val outgoing = Channel<Unit>(Channel.CONFLATED)

        fun nextFrame(): ByteArray? {
            cancelled.firstOrNull()?.let { id ->
                cancelled.remove(id)
                return buildJsonObject { put("id", id); put("operation", "cancel") }.toString().toByteArray(Charsets.UTF_8)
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
