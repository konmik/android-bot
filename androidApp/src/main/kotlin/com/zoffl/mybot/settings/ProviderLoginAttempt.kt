package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import java.util.UUID

fun interface ProviderLoginFactory {
    fun create(provider: String, method: String): ProviderLogin
}

class ProviderLoginAttempt(
    private val worker: ProviderWorker,
    private val commands: ProviderCatalogCommands,
    private val provider: String,
    private val method: String,
) : ProviderLogin {
    private val mutableState = MutableStateFlow(ProviderAuthState())
    override val state = mutableState.asStateFlow()
    private var runningJob: Job? = null

    @Synchronized
    fun attach(id: String) {
        if (state.value.phase != ProviderAuthPhase.Queued) throw CancellationException("Authentication cancelled.")
        mutableState.value = state.value.copy(phase = ProviderAuthPhase.Running, requestId = id, running = true)
    }

    @Synchronized
    fun <T> commit(operation: () -> T): T {
        if (state.value.phase != ProviderAuthPhase.Running) throw CancellationException("Authentication cancelled.")
        return operation()
    }

    @Synchronized
    fun owns(command: JsonObject?): Boolean = state.value.phase == ProviderAuthPhase.Running &&
        (command?.get("type")?.jsonPrimitive?.content != "login" || command["id"]?.jsonPrimitive?.content == state.value.requestId)

    @Synchronized
    fun requestId(): String? = state.value.requestId

    @Synchronized
    fun disconnected() {
        mutableState.value = state.value.copy(running = false, prompt = null)
    }

    @Synchronized
    fun receive(event: JsonObject) {
        if (state.value.phase == ProviderAuthPhase.Running && event["requestId"]?.jsonPrimitive?.content == state.value.requestId)
            mutableState.value = state.value.receive(event)
    }

    override suspend fun run(): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        val owner = currentCoroutineContext()[Job]
        synchronized(this) {
            if (state.value.phase == ProviderAuthPhase.Closed) return Result.Failure("Authentication is closed.")
            if (state.value.phase != ProviderAuthPhase.New) return Result.Failure("Authentication has already started.")
            runningJob = owner
            mutableState.value = state.value.copy(phase = ProviderAuthPhase.Queued)
        }
        try {
            return worker.authenticate(this) { commands.request("login", buildJsonObject { put("provider", provider); put("method", method) }, login = this).map { } }
        } finally {
            synchronized(this) {
                if (state.value.phase != ProviderAuthPhase.Closed) mutableState.value = ProviderAuthState(phase = ProviderAuthPhase.Finished)
                runningJob = null
            }
        }
    }

    override fun respond(promptId: String, value: String): Result<Unit, String> {
        val submission = UUID.randomUUID().toString()
        synchronized(this) {
            val current = state.value
            if (current.phase != ProviderAuthPhase.Running || current.prompt?.id != promptId || current.submission != null) return Result.Success(Unit)
            mutableState.value = current.copy(submission = submission)
        }
        val result = worker.respond(this, promptId, value)
        synchronized(this) {
            val current = state.value
            if (current.submission == submission) mutableState.value = current.copy(submission = null,
                prompt = if (result is Result.Success && current.prompt?.id == promptId) null else current.prompt,
                message = if (result is Result.Success && current.prompt?.id == promptId) "Submitting response..." else current.message)
        }
        return result
    }

    override fun close() {
        val stopped = synchronized(this) {
            if (state.value.phase == ProviderAuthPhase.Closed) return
            val id = state.value.requestId
            mutableState.value = ProviderAuthState(phase = ProviderAuthPhase.Closed, requestId = id)
            runningJob to id
        }
        stopped.first?.cancel()
        worker.cancelAuthentication(this, stopped.second)
    }
}
