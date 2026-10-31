package com.zoffl.mybot.settings

import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.DisplayPolicy
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.map
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.serialization.appJson
import java.io.BufferedWriter
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

fun interface ProviderConnectionFactory {
    suspend operator fun invoke(id: String, owner: String, cwd: String): Result<AgentConnection, String>
}

fun interface ProviderEventReader {
    suspend fun read(connection: AgentConnection, onLine: (String) -> Boolean)
}

suspend fun readProviderEvents(connection: AgentConnection, onLine: (String) -> Boolean) {
    connection.input.bufferedReader().useLines { lines ->
        for (line in lines) if (!onLine(line)) return
    }
}

sealed interface ProviderConnectionStatus {
    data object Disconnected : ProviderConnectionStatus
    data class Opening(val id: String) : ProviderConnectionStatus
    data class Connected(val id: String) : ProviderConnectionStatus
    data object Closed : ProviderConnectionStatus
}

data class ProviderWorkerState(
    val connection: ProviderConnectionStatus = ProviderConnectionStatus.Disconnected,
    val requests: Int = 0,
    val authenticating: Boolean = false,
    val uiVisible: Boolean = false,
    val activityRevision: Long = 0L,
) {
    val busy: Boolean get() = requests > 0 || authenticating
}

data class ProviderWorkerReply(val connectionId: String, val catalog: ProviderCatalog)

class ProviderWorker(
    private val catalogs: ProviderCatalogRepository,
    private val deviceControl: DeviceControl,
    ioDispatcher: CoroutineDispatcher,
    private val openConnection: ProviderConnectionFactory,
    private val eventReader: ProviderEventReader,
    private val waitForIdle: suspend (Long) -> Unit = { delay(it.milliseconds) },
) : AutoCloseable {
    private class Connection(val id: String, val transport: AgentConnection) {
        val writer: BufferedWriter = transport.output.bufferedWriter()
        val writes = Any()
    }
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operations = Mutex()
    private val lock = Any()
    private val mutableState = MutableStateFlow(ProviderWorkerState())
    val state = mutableState.asStateFlow()
    private var connection: Connection? = null
    private var responseId: String? = null
    private var response: CompletableDeferred<Result<JsonObject, String>>? = null
    private var authentication: ProviderLoginAttempt? = null
    private var cancellations = emptyList<String>()

    init {
        scope.launch {
            combine(state, catalogs.state) { worker, data ->
                (worker.connection as? ProviderConnectionStatus.Connected)?.id
                    ?.takeIf { !worker.uiVisible && !worker.busy && data.catalog?.refreshing != true }
                    ?.let { it to worker.activityRevision }
            }.distinctUntilChanged().collectLatest { candidate ->
                if (candidate != null) {
                    waitForIdle(900_000)
                    currentCoroutineContext().ensureActive()
                    val released = synchronized(lock) {
                        val current = state.value
                        if ((current.connection as? ProviderConnectionStatus.Connected)?.id != candidate.first || current.activityRevision != candidate.second || current.uiVisible || current.busy || catalogs.state.value.catalog?.refreshing == true) return@synchronized null
                        connection.also { connection = null; mutableState.value = current.copy(connection = ProviderConnectionStatus.Disconnected) }
                    }
                    released?.transport?.close()
                }
            }
        }
    }

    fun setUiVisible(visible: Boolean) {
        synchronized(lock) {
            val current = state.value
            if (current.uiVisible != visible) mutableState.value = current.copy(uiVisible = visible, activityRevision = current.activityRevision + 1)
        }
    }

    private suspend fun connect(requestContext: ProviderContext): Result<Connection, String> {
        val id = UUID.randomUUID().toString()
        synchronized(lock) {
            if (state.value.connection == ProviderConnectionStatus.Closed) return Result.Failure("Provider settings are closed.")
            connection?.let { return Result.Success(it) }
            mutableState.value = state.value.copy(connection = ProviderConnectionStatus.Opening(id))
        }
        var owner: String? = null
        var acquired: AgentConnection? = null
        var installed = false
        try {
            val registered = deviceControl.register(DisplayPolicy.VirtualOnly)
            owner = registered
            val transport = withContext(NonCancellable) {
                openConnection(id, registered, requestContext.cwd).also { if (it is Result.Success) acquired = it.value }
            }.getOrElse { currentCoroutineContext().ensureActive(); return Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            val resource = Connection(id, transport)
            synchronized(lock) {
                if (state.value.connection != ProviderConnectionStatus.Opening(id)) return Result.Failure("Provider settings are closed.")
                connection = resource
                mutableState.value = state.value.copy(connection = ProviderConnectionStatus.Connected(id))
                installed = true
            }
            scope.launch {
                val stopped = captureResult({ it.message ?: "Provider settings stopped." }) { eventReader.read(transport) { receive(resource, it) } }
                disconnect(resource, (stopped as? Result.Failure)?.error ?: "Provider settings stopped.")
            }
            return Result.Success(resource)
        } finally {
            if (!installed) {
                synchronized(lock) {
                    if (state.value.connection == ProviderConnectionStatus.Opening(id)) mutableState.value = state.value.copy(connection = ProviderConnectionStatus.Disconnected)
                }
                try { acquired?.close() } finally { owner?.let { deviceControl.unregister(it) } }
            }
        }
    }

    private fun receive(resource: Connection, line: String): Boolean {
        val event = appJson.parseToJsonElement(line).jsonObject
        if (event["type"]?.jsonPrimitive?.content == "fatal") {
            disconnect(resource, event["error"]?.jsonPrimitive?.content ?: "Provider settings stopped.")
            return false
        }
        val pending = synchronized(lock) {
            if (connection !== resource) return false
            when (event["type"]?.jsonPrimitive?.content) {
                "response" -> if (responseId == event["id"]?.jsonPrimitive?.content) response.also { response = null; responseId = null } else null
                "catalog" -> {
                    val catalog = appJson.decodeFromJsonElement<ProviderCatalog>(event.getValue("data"))
                    if (catalogs.state.value.catalog?.refreshing == true || catalog.refreshing) {
                        mutableState.value = state.value.copy(activityRevision = state.value.activityRevision + 1)
                    }
                    catalogs.publish(catalog)
                    null
                }
                "auth_prompt", "auth_prompt_closed", "auth_event" -> { authentication?.receive(event); null }
                else -> null
            }
        }
        pending?.complete(Result.Success(event))
        return true
    }

    private fun disconnect(resource: Connection, message: String) {
        val pending = synchronized(lock) {
            if (connection !== resource) return
            connection = null
            authentication?.disconnected()
            catalogs.disconnected(message)
            mutableState.value = state.value.copy(connection = ProviderConnectionStatus.Disconnected)
            response.also { response = null; responseId = null; cancellations = emptyList() }
        }
        pending?.complete(Result.Failure(message))
        resource.transport.close()
    }

    private fun write(resource: Connection, command: JsonObject? = null, login: ProviderLoginAttempt? = null): Result<Unit, String> = synchronized(resource.writes) {
        val queued = synchronized(lock) {
            if (connection !== resource) return Result.Failure("Provider settings are not running.")
            if (login != null && (authentication !== login || !login.owns(command))) throw CancellationException("Authentication cancelled.")
            cancellations.also { cancellations = emptyList() }
        }
        captureResult({ it.message ?: "Provider settings stopped." }) {
            for (value in queued.map { id -> buildJsonObject { put("type", "cancel_auth"); put("requestId", id) } } + listOfNotNull(command)) {
                resource.writer.write(value.toString())
                resource.writer.newLine()
            }
            resource.writer.flush()
        }
    }

    fun cancelAuthentication(login: ProviderLoginAttempt, requestId: String?) {
        val resource = synchronized(lock) {
            if (authentication !== login || requestId == null) return
            cancellations = (cancellations + requestId).distinct()
            connection
        }
        resource?.let { write(it).handleFailure { login.disconnected() } }
    }

    fun respond(login: ProviderLoginAttempt, promptId: String, value: String): Result<Unit, String> {
        val resource = synchronized(lock) { connection } ?: return Result.Failure("Provider settings are not running.")
        return write(resource, buildJsonObject { put("type", "auth_response"); put("promptId", promptId); put("value", value) }, login)
    }

    suspend fun authenticate(login: ProviderLoginAttempt, operation: suspend () -> Result<Unit, String>): Result<Unit, String> {
        synchronized(lock) {
            if (state.value.connection == ProviderConnectionStatus.Closed) return Result.Failure("Authentication is closed.")
            if (authentication != null) return Result.Failure("Authentication is already running.")
            authentication = login
            mutableState.value = state.value.copy(authenticating = true, activityRevision = state.value.activityRevision + 1)
        }
        try {
            val result = operation()
            if (result is Result.Failure) cancelAuthentication(login, login.requestId())
            return result
        } catch (cancelled: CancellationException) {
            cancelAuthentication(login, login.requestId())
            throw cancelled
        } finally {
            synchronized(lock) {
                if (authentication === login) { authentication = null; mutableState.value = state.value.copy(authenticating = false) }
            }
        }
    }

    suspend fun <T> withRequest(operation: suspend () -> Result<T, String>): Result<T, String> {
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            if (state.value.connection == ProviderConnectionStatus.Closed) return Result.Failure("Provider settings are closed.")
            mutableState.value = state.value.copy(requests = state.value.requests + 1, activityRevision = state.value.activityRevision + 1)
        }
        try { return operations.withLock { operation() } }
        finally { synchronized(lock) { mutableState.value = state.value.copy(requests = state.value.requests - 1) } }
    }

    suspend fun request(requestContext: ProviderContext, type: String, fields: JsonObject = JsonObject(emptyMap()), timeout: Long = 60_000, login: ProviderLoginAttempt? = null): Result<ProviderWorkerReply, String> {
        val resource = connect(requestContext).getOrElse { return Result.Failure(it) }
        val id = UUID.randomUUID().toString()
        val pending = CompletableDeferred<Result<JsonObject, String>>()
        synchronized(lock) {
            if (connection !== resource) return Result.Failure("Provider settings stopped.")
            login?.attach(id)
            responseId = id
            response = pending
        }
        try {
            currentCoroutineContext().ensureActive()
            write(resource, JsonObject(fields + mapOf("id" to JsonPrimitive(id), "type" to JsonPrimitive(type), "context" to appJson.encodeToJsonElement(requestContext))), login)
                .handleFailure { return Result.Failure(it) }
            val received = try { withTimeout(timeout.milliseconds) { pending.await() } }
            catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); return Result.Failure("Provider operation timed out.") }
                .getOrElse { return Result.Failure(it) }
            if ((received["success"] as? JsonPrimitive)?.booleanOrNull != true) return Result.Failure((received["error"] as? JsonPrimitive)?.content ?: "Provider operation failed.")
            return captureResult("Provider operation failed.") { appJson.decodeFromJsonElement<ProviderCatalog>(received.getValue("data")) }.map { ProviderWorkerReply(resource.id, it) }
        } finally {
            synchronized(lock) { if (responseId == id) { responseId = null; response = null } }
        }
    }

    fun <T> commit(connectionId: String, operation: () -> Result<T, String>): Result<T, String> = synchronized(lock) {
        if (connection?.id != connectionId) Result.Failure("Provider settings stopped.") else operation()
    }

    override fun close() {
        val released = synchronized(lock) {
            if (state.value.connection == ProviderConnectionStatus.Closed) return
            mutableState.value = state.value.copy(connection = ProviderConnectionStatus.Closed)
            authentication?.disconnected()
            response?.complete(Result.Failure("Provider settings are closed."))
            response = null
            responseId = null
            connection.also { connection = null; cancellations = emptyList() }
        }
        scope.cancel()
        released?.transport?.close()
    }
}
