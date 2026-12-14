package com.zoffl.mybot.gateway.device

import android.content.Context
import android.os.Build
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

enum class AdbAuthorization { Unknown, Accepted, PairingRequired }

enum class AdbTargetStatus { Hidden, TakenOver }

data class AdbTargetState(val connectionGeneration: Long, val generation: Long, val status: AdbTargetStatus)

data class AdbTransportSnapshot(
    val connected: Boolean = false,
    val generation: Long = 0,
    val connecting: Boolean = false,
    val targets: Map<String, AdbTargetState> = emptyMap(),
    val authorization: AdbAuthorization = AdbAuthorization.Unknown,
)

enum class AdbTransportEvent { Updated, Disconnected }

class AdbTransport(private val context: Context, private val ioDispatcher: CoroutineDispatcher) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = ReentrantLock()
    private val adbLock = Mutex()
    private val mutableEvents = MutableSharedFlow<AdbTransportEvent>(extraBufferCapacity = 64)
    val events: Flow<AdbTransportEvent> = mutableEvents
    @Volatile private var current = AdbTransportSnapshot()
    private var attempt: Attempt? = null
    private var session: Session? = null
    private var adbManager: Manager? = null

    fun snapshot(): AdbTransportSnapshot = current

    fun forgetTarget(owner: String) {
        lock.withLock { current = current.copy(targets = current.targets - owner) }
    }

    fun requireConnected(): Result<Unit, DeviceError> = lock.withLock {
        if (session != null) Result.Success(Unit) else Result.Failure(disconnected())
    }

    suspend fun connect(port: Int, allowAuthorizationPrompt: Boolean = false): Result<Unit, String> =
        if (port in 1..65535) startHelper(port, allowAuthorizationPrompt)
        else Result.Failure("Enter a valid connection port.")

    suspend fun restartHelper(): Result<Unit, String> =
        if (current.connected) Result.Success(Unit) else startHelper(null, false)

    private suspend fun startHelper(port: Int?, allowAuthorizationPrompt: Boolean): Result<Unit, String> {
        if (port == null && !adbLock.withLock { adbManager?.isConnected == true }) {
            return Result.Failure("Android debugging disconnected.")
        }
        val caller = currentCoroutineContext()
        val connecting = Attempt()
        val retired = lock.withLock {
            caller.ensureActive()
            if (session != null) return Result.Success(Unit)
            val previous = current
            val oldAttempt = attempt
            attempt = connecting
            publish(previous.copy(connected = false, generation = previous.generation + 1, connecting = true))
            oldAttempt
        }
        retired?.close()
        val worker = scope.async {
            val connectedAdb = try { connectAdb(port, allowAuthorizationPrompt) }
            catch (_: AdbAuthenticationFailedException) { return@async pairingRequired(connecting) }
            catch (_: AdbPairingRequiredException) { return@async pairingRequired(connecting) }
            val manager = connectedAdb.getOrElse { return@async Result.Failure(it) }
            lock.withLock {
                val previous = current
                if (attempt === connecting && previous.authorization == AdbAuthorization.PairingRequired) {
                    publish(previous.copy(authorization = AdbAuthorization.Unknown))
                }
            }
            val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            connecting.own(listener)
            listener.soTimeout = 15_000
            val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val source = "'" + context.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
            val command = "shell:CLASSPATH=$source nohup setsid app_process /system/bin com.zoffl.mybot.service.device.HiddenAppServer ${context.packageName} --callback ${listener.localPort} $secret </dev/null >/dev/null 2>&1 & read -r ready"
            val bootstrap = runInterruptible { manager.openStream(command).also(connecting::own) }
            val socket = listener.accept()
            connecting.own(socket)
            socket.soTimeout = 10_000
            authenticateHelper(socket, secret).getOrElse { return@async Result.Failure(it) }
            val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
            val ready = readBoundedLine(reader, 1_048_576, DeviceError("adb_failed", "Android debugging response is too large.")).getOrElse { return@async Result.Failure(it.message) }
                ?: return@async Result.Failure("The Android debugging helper stopped.")
            val event = Json.parseToJsonElement(ready).jsonObject
            if (event["event"]?.jsonPrimitive?.contentOrNull != "ready") return@async Result.Failure(event["message"]?.jsonPrimitive?.contentOrNull ?: "The Android debugging helper did not start.")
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
            }.getOrElse { return@async Result.Failure(it) }
            bootstrap.close()
            listener.close()
            Result.Success(Session(socket, reader))
        }
        var connected: Session? = null
        try {
            val result = withTimeout(30_000) { worker.await() }
            val active = result.getOrElse { return Result.Failure(it) }
            connected = active
            currentCoroutineContext().ensureActive()
            val accepted = lock.withLock {
                caller.ensureActive()
                if (attempt !== connecting) false else {
                    connecting.release(active.socket)
                    attempt = null
                    session = active
                    active.generation = current.generation + 1
                    publish(current.copy(
                        connected = true, generation = active.generation, connecting = false, authorization = AdbAuthorization.Accepted,
                    ))
                    true
                }
            }
            if (!accepted) return Result.Failure("Android debugging setup was cancelled.")
            scope.launch { read(active) }
            scope.launch { write(active) }
            return Result.Success(Unit)
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            return Result.Failure("Android debugging connection timed out.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return Result.Failure(error.message ?: "Android debugging connection failed.")
        } finally {
            lock.withLock {
                if (attempt === connecting) {
                    attempt = null
                    publish(current.copy(connecting = false))
                }
            }
            connecting.close()
            worker.cancel()
            val unused = connected
            if (unused != null && lock.withLock { session !== unused }) unused.close()
        }
    }

    private suspend fun connectAdb(port: Int?, allowAuthorizationPrompt: Boolean): Result<Manager, String> = adbLock.withLock {
        adbManager?.let { previous ->
            if (previous.isConnected) return@withLock Result.Success(previous)
            try { previous.disconnect() } catch (_: IOException) { }
        }
        adbManager = null
        if (port == null) return@withLock Result.Failure("Android debugging disconnected.")
        val identity = AdbIdentityStore(context).load().getOrElse { return@withLock Result.Failure(it) }
        val manager = Manager(identity).apply { isThrowOnUnauthorised = !allowAuthorizationPrompt }
        try {
            if (runInterruptible { manager.connect("127.0.0.1", port) }) Result.Success(manager)
            else Result.Failure("Android debugging connection failed.")
        } finally {
            if (manager.isConnected) adbManager = manager
            else try { manager.disconnect() } catch (_: IOException) { }
        }
    }

    private fun pairingRequired(connecting: Attempt): Result.Failure<String> {
        lock.withLock {
            if (attempt === connecting) publish(current.copy(authorization = AdbAuthorization.PairingRequired))
        }
        return Result.Failure("Pair with Android debugging in Settings to use device control.")
    }

    suspend fun rpc(owner: String, operation: String, args: JsonObject = buildJsonObject {}): Result<JsonObject, DeviceError> = withContext(ioDispatcher) {
        val id = UUID.randomUUID().toString()
        val request = buildJsonObject {
            put("id", id)
            put("owner", owner)
            put("operation", operation)
            put("args", args)
        }
        val encoded = request.toString().toByteArray(Charsets.UTF_8)
        if (encoded.size > 1_048_576) return@withContext Result.Failure(DeviceError("invalid_arguments", "Hidden request is too large."))
        val response = CompletableDeferred<Result<JsonObject, DeviceError>>()
        val active = lock.withLock {
            val activeSession = session ?: return@withContext Result.Failure(disconnected())
            if (activeSession.pending.size >= 32) {
                return@withContext Result.Failure(DeviceError("busy", "Too many pending phone commands."))
            }
            val generation = (args["targetGeneration"] as? JsonPrimitive)?.longOrNull
            activeSession.pending[id] = Pending(owner, operation, generation, response, encoded)
            activeSession.outgoing.trySend(Unit)
            activeSession
        }
        try {
            withTimeout(30_000L) { response.await() }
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
        } catch (_: IOException) {
            retire(active)
        }
    }

    fun disconnect(expectedGeneration: Long? = null): Boolean = closeSession(expectedGeneration, unsolicited = false)

    private fun closeSession(expectedGeneration: Long?, unsolicited: Boolean): Boolean {
        val retired = lock.withLock {
            val previous = current
            if (expectedGeneration != null && expectedGeneration != previous.generation) return false
            val oldSession = session
            val oldAttempt = attempt
            session = null
            attempt = null
            publish(
                previous.copy(
                    connected = false,
                    generation = previous.generation + 1,
                    connecting = false,
                    authorization = if (expectedGeneration == null) AdbAuthorization.Unknown else previous.authorization,
                ),
                disconnected = unsolicited,
            )
            oldSession?.pending?.values?.forEach { it.response.complete(Result.Failure(disconnected())) }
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

    private fun read(active: Session) {
        try {
            while (true) {
                val line = readBoundedLine(active.reader, 16_777_216, DeviceError("adb_failed", "Android debugging response is too large.")).getOrElse { continue }
                    ?: break
                val value = try { Json.parseToJsonElement(line) as? JsonObject }
                catch (_: SerializationException) { null } ?: continue
                lock.withLock {
                    if (session !== active) return
                    if ((value["event"] as? JsonPrimitive)?.contentOrNull == "takeover") {
                        val owner = (value["owner"] as? JsonPrimitive)?.contentOrNull
                        val generation = (value["generation"] as? JsonPrimitive)?.longOrNull
                        if (owner != null && generation != null) publishTarget(owner, active.generation, generation, AdbTargetStatus.TakenOver)
                    } else {
                        val id = (value["id"] as? JsonPrimitive)?.contentOrNull
                        active.pending.remove(id)?.let { pending ->
                            val result = decodeAdbReply(value)
                            when (result) {
                                is Result.Success -> when (pending.operation) {
                                    "launch" -> when (val launched = validateHiddenLaunchReply(result.value)) {
                                        is Result.Success -> publishTarget(pending.owner, active.generation, launched.value, AdbTargetStatus.Hidden)
                                        is Result.Failure -> Unit
                                    }
                                    "clear", "visible-launch" -> forgetTarget(pending.owner)
                                    else -> Unit
                                }
                                is Result.Failure -> if (result.error.code == "user_takeover") {
                                    current.targets[pending.owner]?.takeIf {
                                        it.connectionGeneration == active.generation && (pending.targetGeneration == null || it.generation == pending.targetGeneration)
                                    }?.let { target ->
                                        publishTarget(pending.owner, active.generation, target.generation, AdbTargetStatus.TakenOver)
                                    }
                                }
                            }
                            pending.response.complete(result)
                        }
                    }
                }
            }
        } catch (_: IOException) {
        } finally { retire(active) }
    }

    private fun publish(next: AdbTransportSnapshot, disconnected: Boolean = false) {
        current = next
        mutableEvents.tryEmit(if (disconnected) AdbTransportEvent.Disconnected else AdbTransportEvent.Updated)
    }

    private fun disconnected() = DeviceError("adb_disconnected", "Android debugging disconnected.")

    private fun publishTarget(owner: String, connectionGeneration: Long, generation: Long, status: AdbTargetStatus) {
        val previous = current
        val existing = previous.targets[owner]
        if (existing?.connectionGeneration == connectionGeneration && (existing.generation > generation ||
                existing.generation == generation && existing.status == AdbTargetStatus.TakenOver)) return
        current = previous.copy(targets = previous.targets + (owner to AdbTargetState(connectionGeneration, generation, status)))
    }

    private class Pending(
        val owner: String,
        val operation: String,
        val targetGeneration: Long?,
        val response: CompletableDeferred<Result<JsonObject, DeviceError>>,
        var frame: ByteArray?,
    )

    private class Session(val socket: Socket, val reader: BufferedReader) : Closeable {
        var generation = 0L
        val pending = mutableMapOf<String, Pending>()
        val cancelled = mutableSetOf<String>()
        val outgoing = Channel<Unit>(Channel.CONFLATED)

        fun nextFrame(): ByteArray? {
            val id = cancelled.firstOrNull()
            if (id != null) {
                cancelled.remove(id)
                return buildJsonObject {
                    put("id", id)
                    put("operation", "cancel")
                }.toString().toByteArray(Charsets.UTF_8)
            }
            return pending.values.firstNotNullOfOrNull { request ->
                request.frame?.also { request.frame = null }
            }
        }

        fun write(encoded: ByteArray) {
            val output = socket.getOutputStream()
            output.write(encoded)
            output.write('\n'.code)
            output.flush()
        }

        override fun close() {
            outgoing.close()
            try { socket.close() } catch (_: IOException) { }
        }
    }

    private class Attempt : Closeable {
        private val lock = ReentrantLock()
        private val resources = mutableListOf<Closeable>()
        private var closed = false
        fun own(resource: Closeable) = lock.withLock {
            if (closed) {
                try { resource.close() } catch (_: Exception) { }
                throw CancellationException("Android debugging setup was cancelled.")
            }
            resources.add(resource)
        }
        fun release(resource: Closeable) { lock.withLock { resources.remove(resource) } }
        override fun close() {
            val owned = lock.withLock {
                closed = true
                resources.toList().asReversed().also { resources.clear() }
            }
            owned.forEach { try { it.close() } catch (_: Exception) { } }
        }
    }

    private class Manager(private val identity: Pair<PrivateKey, Certificate>) : AbsAdbConnectionManager() {
        init {
            api = Build.VERSION.SDK_INT
            setTimeout(10, TimeUnit.SECONDS)
        }
        override fun getPrivateKey(): PrivateKey = identity.first
        override fun getCertificate(): Certificate = identity.second
        override fun getDeviceName(): String = "MyBot"
    }
}
