package com.zoffl.mybot.stateful.device

import android.content.Context
import android.os.Build
import com.zoffl.mybot.gateway.device.AdbIdentityStore
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.authenticateHelper
import com.zoffl.mybot.gateway.device.decodeAdbReply
import com.zoffl.mybot.gateway.device.readBoundedLine
import com.zoffl.mybot.gateway.device.validateHiddenLaunchReply
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbStream
import java.io.Closeable
import java.io.BufferedReader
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class AdbConnectionState(
    val connected: Boolean = false,
    val generation: Long = 0,
    val connecting: Boolean = false,
    val targets: Map<String, AdbTargetState> = emptyMap(),
    val authorization: AdbAuthorization = AdbAuthorization.Unknown,
)

enum class AdbAuthorization { Unknown, Accepted, PairingRequired }

enum class AdbTargetStatus { Hidden, TakenOver }

data class AdbTargetState(val connectionGeneration: Long, val generation: Long, val status: AdbTargetStatus)

class AdbConnection(private val context: Context, private val leases: AdbInputLeases, private val ioDispatcher: CoroutineDispatcher) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = ReentrantLock()
    private val mutableState = MutableStateFlow(AdbConnectionState())
    val state = mutableState.asStateFlow()
    private var attempt: Attempt? = null
    private var session: Session? = null

    fun forgetTarget(owner: String) { lock.withLock { mutableState.value = mutableState.value.copy(targets = mutableState.value.targets - owner) } }

    fun requireConnected(): Result<Unit, DeviceError> = lock.withLock {
        if (session != null) Result.Success(Unit) else Result.Failure(disconnected())
    }

    suspend fun connect(port: Int, allowAuthorizationPrompt: Boolean = false): Result<Unit, String> {
        if (port !in 1..65535) return Result.Failure("Enter a valid connection port.")
        val caller = currentCoroutineContext()
        val connecting = Attempt()
        val retired = lock.withLock {
            caller.ensureActive()
            if (session != null) return Result.Success(Unit)
            val previous = mutableState.value
            val oldAttempt = attempt
            attempt = connecting
            mutableState.value = previous.copy(connected = false, generation = previous.generation + 1, connecting = true)
            oldAttempt
        }
        retired?.close()
        val worker = scope.async {
            val identity = AdbIdentityStore(context).load().getOrElse { return@async Result.Failure(it) }
            val manager = Manager(identity).apply { isThrowOnUnauthorised = !allowAuthorizationPrompt }
            try {
                connecting.own(manager)
                currentCoroutineContext().ensureActive()
                val authenticated = try {
                    runInterruptible { manager.connect("127.0.0.1", port) }
                } catch (_: AdbAuthenticationFailedException) {
                    return@async pairingRequired(connecting)
                } catch (_: AdbPairingRequiredException) {
                    return@async pairingRequired(connecting)
                }
                if (!authenticated) return@async Result.Failure("Android debugging connection failed.")
                lock.withLock {
                    val previous = mutableState.value
                    if (attempt === connecting && previous.authorization == AdbAuthorization.PairingRequired) {
                        mutableState.value = previous.copy(authorization = AdbAuthorization.Unknown)
                    }
                }
                val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
                connecting.own(listener)
                listener.soTimeout = 15_000
                val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
                val source = "'" + context.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
                val command = "shell:CLASSPATH=$source nohup setsid app_process /system/bin com.zoffl.mybot.service.device.HiddenAppServer ${context.packageName} --callback ${listener.localPort} $secret </dev/null >/dev/null 2>&1 & read -r ready"
                val bootstrap = runInterruptible { manager.openStream(command) }
                connecting.own(bootstrap)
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
                    bootstrap.openOutputStream().apply { write(10); flush() }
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
            } finally {
                try { manager.close() } catch (_: Exception) { }
            }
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
                    active.generation = mutableState.value.generation + 1
                    mutableState.value = mutableState.value.copy(
                        connected = true, generation = active.generation, connecting = false, authorization = AdbAuthorization.Accepted,
                    )
                    true
                }
            }
            if (!accepted) return Result.Failure("Android debugging setup was cancelled.")
            scope.launch { read(active) }
            return Result.Success(Unit)
        } catch (error: TimeoutCancellationException) {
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
                    mutableState.value = mutableState.value.copy(connecting = false)
                }
            }
            connecting.close()
            worker.cancel()
            val unused = connected
            if (unused != null && lock.withLock { session !== unused }) unused.close()
        }
    }

    private fun pairingRequired(connecting: Attempt): Result.Failure<String> {
        lock.withLock {
            if (attempt === connecting) mutableState.value = mutableState.value.copy(authorization = AdbAuthorization.PairingRequired)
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
            session?.also { it.pending[id] = Pending(owner, operation, (args["targetGeneration"] as? JsonPrimitive)?.longOrNull, response) }
        } ?: return@withContext Result.Failure(disconnected())
        var sent = false
        val worker = scope.async {
            active.writes.withLock {
                currentCoroutineContext().ensureActive()
                if (lock.withLock { session !== active || id !in active.pending }) return@async Result.Failure(disconnected())
                sent = write(active, encoded)
                if (!sent) return@async Result.Failure(disconnected())
            }
            response.await()
        }
        try {
            withTimeout(30_000L) { worker.await() }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.Failure(DeviceError("adb_timeout", "Android debugging command timed out."))
        } finally {
            worker.cancel()
            val pending = lock.withLock { active.pending.remove(id) }
            if (pending != null) withContext(NonCancellable) {
                active.writes.withLock {
                    if (sent && lock.withLock { session === active }) {
                        val cancel = buildJsonObject {
                            put("id", id)
                            put("operation", "cancel")
                        }
                        write(active, cancel.toString().toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
    }

    private fun write(active: Session, encoded: ByteArray): Boolean {
        val deadline = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            delay(10_000L)
            retire(active)
        }
        return try {
            active.write(encoded)
            true
        } catch (_: IOException) {
            retire(active)
            false
        } finally { deadline.cancel() }
    }

    fun disconnectTransport(expectedGeneration: Long? = null) {
        val retired = lock.withLock {
            val previous = mutableState.value
            if (expectedGeneration != null && expectedGeneration != previous.generation) return
            val oldSession = session
            val oldAttempt = attempt
            session = null
            attempt = null
            mutableState.value = previous.copy(
                connected = false, generation = previous.generation + 1, connecting = false,
                authorization = if (expectedGeneration == null) AdbAuthorization.Unknown else previous.authorization,
            )
            oldSession?.pending?.values?.forEach { it.response.complete(Result.Failure(disconnected())) }
            oldSession?.pending?.clear()
            leases.clear()
            oldSession to oldAttempt
        }
        retired.first?.close()
        retired.second?.close()
    }

    private fun retire(active: Session) {
        if (lock.withLock { session !== active }) return
        disconnectTransport(expectedGeneration = active.generation)
    }

    private fun read(active: Session) {
        try {
            while (true) {
                val line = readBoundedLine(active.reader, 16_777_216, DeviceError("adb_failed", "Android debugging response is too large.")).getOrElse { break }
                    ?: break
                val value = Json.parseToJsonElement(line).jsonObject
                lock.withLock {
                    if (session !== active) return
                    if (value["event"]?.jsonPrimitive?.contentOrNull == "takeover") {
                        val owner = value["owner"]?.jsonPrimitive?.contentOrNull
                        val generation = value["generation"]?.jsonPrimitive?.longOrNull
                        if (owner != null && generation != null) publishTarget(owner, active.generation, generation, AdbTargetStatus.TakenOver)
                    } else {
                        val id = value["id"]?.jsonPrimitive?.contentOrNull
                        val result = decodeAdbReply(value)
                        active.pending[id]?.let { pending ->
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
                                    mutableState.value.targets[pending.owner]?.takeIf {
                                        it.connectionGeneration == active.generation && (pending.targetGeneration == null || it.generation == pending.targetGeneration)
                                    }?.let { target ->
                                        publishTarget(pending.owner, active.generation, target.generation, AdbTargetStatus.TakenOver)
                                    }
                                }
                            }
                            active.pending.remove(id)?.response?.complete(result)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally { retire(active) }
    }

    private fun disconnected() = DeviceError("adb_disconnected", "Android debugging disconnected.")

    private fun publishTarget(owner: String, connectionGeneration: Long, generation: Long, status: AdbTargetStatus) {
        val previous = mutableState.value
        val current = previous.targets[owner]
        if (current?.connectionGeneration == connectionGeneration && (current.generation > generation ||
                current.generation == generation && current.status == AdbTargetStatus.TakenOver)) return
        mutableState.value = previous.copy(targets = previous.targets + (owner to AdbTargetState(connectionGeneration, generation, status)))
    }

    private class Pending(val owner: String, val operation: String, val targetGeneration: Long?, val response: CompletableDeferred<Result<JsonObject, DeviceError>>)

    private class Session(val socket: Socket, val reader: BufferedReader) : Closeable {
        var generation = 0L
        val pending = mutableMapOf<String, Pending>()
        val writes = Mutex()
        fun write(encoded: ByteArray) {
            val output = socket.getOutputStream()
            output.write(encoded)
            output.write('\n'.code)
            output.flush()
        }
        override fun close() { try { socket.close() } catch (_: Exception) { } }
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
