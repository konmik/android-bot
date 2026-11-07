package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.util.UUID
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class AgentWorkerId(val value: String)

class AgentHostGateway(
    private val launcher: AgentProcessLauncher,
    private val storage: AgentStorage,
    private val deviceControl: AndroidDeviceControl,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private class Host(val process: Process, val group: Int) {
        val frames = Channel<JsonObject>(Channel.UNLIMITED)
        val stopped = CompletableDeferred<Result<Unit, String>>()
        var failure: String? = null
        var diagnostics = ""
        var stopping = false
    }

    private class Worker(val id: AgentWorkerId, val savedId: String, val owner: String) {
        val events = Channel<JsonObject>(Channel.UNLIMITED)
        val finished = CompletableDeferred<Result<Unit, String>>()
        var host: Host? = null
        var closing = false
        var finishing = false
        var failure: String? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = Any()
    private val startup = Mutex()
    private val workers = mutableMapOf<AgentWorkerId, Worker>()
    private val owners = mutableMapOf<String, Worker>()
    private val storageClaims = mutableMapOf<String, Set<String>>()
    private val retentions = mutableSetOf<String>()
    private var host: Host? = null

    suspend fun retain(): Result<String, String> {
        val token = UUID.randomUUID().toString()
        synchronized(lock) { retentions.add(token) }
        var retained = false
        try {
            val result = acquireHost()
            currentCoroutineContext().ensureActive()
            if (result is Result.Failure) return result
            retained = true
            return Result.Success(token)
        } finally {
            if (!retained) release(token)
        }
    }

    fun release(token: String) {
        synchronized(lock) { retentions.remove(token) }
        stopUnusedHost()
    }

    suspend fun open(savedId: String, cwd: String, owner: String, settings: Boolean = false, directory: File? = null): Result<AgentWorkerId, String> {
        val valid = captureResult("Invalid conversation ID.") { UUID.fromString(savedId).toString() == savedId }
            .getOrElse { return Result.Failure(it) }
        if (!valid) return Result.Failure("Invalid conversation ID.")
        val worker = Worker(AgentWorkerId(UUID.randomUUID().toString()), savedId, owner)
        while (true) {
            val previous = synchronized(lock) {
                if (storageClaims.values.any { savedId in it }) return Result.Failure("The conversation storage is being removed.")
                owners[savedId]?.also {
                    if (!it.closing) return Result.Failure("The conversation is already running.")
                } ?: run {
                    owners[savedId] = worker
                    workers[worker.id] = worker
                    null
                }
            }
            if (previous == null) break
            previous.finished.await().getOrElse { return Result.Failure(it) }
        }
        var accepted = false
        try {
            val prepared = withContext(ioDispatcher) {
                val working = if (directory == null) storage.workspace else File(storage.projects, directory.name)
                if (!working.isDirectory && !working.mkdirs()) return@withContext Result.Failure("Could not create the workspace.")
                val session = File(storage.sessions, savedId)
                if (!session.isDirectory && !session.mkdirs()) return@withContext Result.Failure("Could not create the session.")
                Result.Success(Unit)
            }
            prepared.getOrElse { return Result.Failure(it) }
            val policy = deviceControl.displayPolicy(owner).getOrElse { return Result.Failure(it.message) }
            val process = acquireHost().getOrElse { return Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                if (process.stopping || worker.closing) return Result.Failure(process.failure ?: "The conversation is closed.")
                worker.host = process
                if (!process.frames.trySend(buildJsonObject {
                    put("type", "open")
                    put("sessionId", savedId)
                    put("cwd", cwd)
                    put("deviceOwner", owner)
                    put("displayPolicy", policy.name)
                    put("settings", settings)
                }).isSuccess) return Result.Failure(process.failure ?: "The agent process stopped.")
            }
            accepted = true
            return Result.Success(worker.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return Result.Failure(error.message ?: "Could not open the conversation.")
        } finally {
            if (!accepted) withContext(NonCancellable) {
                close(worker.id)
                awaitClosed(worker.id).getOrElse { }
            }
        }
    }

    fun events(id: AgentWorkerId): Flow<JsonObject> = flow {
        val worker = synchronized(lock) { workers[id] } ?: return@flow
        emitAll(worker.events.receiveAsFlow())
    }

    fun send(id: AgentWorkerId, command: JsonObject): Result<Unit, String> = synchronized(lock) {
        val worker = workers[id] ?: return Result.Failure("The conversation is closed.")
        val process = worker.host
        if (worker.closing || process == null || process.stopping) return Result.Failure(worker.failure ?: process?.failure ?: "The conversation is closed.")
        if (!process.frames.trySend(buildJsonObject {
            put("type", "command")
            put("sessionId", worker.savedId)
            put("command", command)
        }).isSuccess) return Result.Failure(process.failure ?: "The agent process stopped.")
        Result.Success(Unit)
    }

    fun close(id: AgentWorkerId) {
        val worker = synchronized(lock) {
            val current = workers[id] ?: return
            if (current.closing) return
            current.closing = true
            val process = current.host
            if (process != null && !process.stopping) process.frames.trySend(buildJsonObject {
                put("type", "close")
                put("sessionId", current.savedId)
            })
            current
        }
        val process = worker.host
        if (process == null) finish(worker)
        else scope.launch {
            if (withTimeoutOrNull(15_000) { worker.finished.await() } == null) stop(process, "The conversation did not stop.")
        }
    }

    suspend fun awaitClosed(id: AgentWorkerId): Result<Unit, String> {
        val worker = synchronized(lock) { workers[id] } ?: return Result.Success(Unit)
        val result = worker.finished.await()
        synchronized(lock) { workers.remove(id, worker) }
        return result
    }

    suspend fun protectStorage(ids: Set<String>): Result<String, String> {
        while (true) {
            val closing = synchronized(lock) {
                if (storageClaims.values.any { claim -> claim.any { it in ids } }) return Result.Failure("The conversation storage is in use.")
                val owned = ids.mapNotNull { owners[it] }
                if (owned.any { !it.closing }) return Result.Failure("The conversation is still running.")
                if (owned.isEmpty()) {
                    val token = UUID.randomUUID().toString()
                    storageClaims[token] = ids.toSet()
                    return Result.Success(token)
                }
                owned
            }
            for (worker in closing) worker.finished.await().getOrElse { return Result.Failure(it) }
        }
    }

    fun releaseStorage(token: String) {
        synchronized(lock) { storageClaims.remove(token) }
    }

    fun prepareBackup(): Result<Unit, String> = synchronized(lock) {
        if (owners.values.any { it.closing }) Result.Failure("Actions are running. Wait until they finish before backing up.")
        else Result.Success(Unit)
    }

    private suspend fun acquireHost(): Result<Host, String> = startup.withLock {
        var existing = synchronized(lock) { host }
        while (existing != null) {
            val current = existing
            if (!synchronized(lock) { current.stopping }) return@withLock Result.Success(current)
            current.stopped.await().getOrElse { return@withLock Result.Failure(it) }
            existing = synchronized(lock) { host }
        }
        withContext(NonCancellable + ioDispatcher) {
            val process = launcher.launch(null, UUID.randomUUID().toString(), "agent-host", "/workspace", listOf("/usr/local/bin/node", "/opt/mybot/host.mjs"))
                .getOrElse { return@withContext Result.Failure(it) }
            val group = agentProcessGroup(process).getOrElse {
                captureResult({ error -> error.message ?: "Could not stop the unclaimed agent process." }) {
                    process.outputStream.close()
                    process.destroyForcibly()
                    process.waitFor()
                }.getOrElse { cleanup -> return@withContext Result.Failure("$it $cleanup") }
                return@withContext Result.Failure(it)
            }
            val created = Host(process, group)
            synchronized(lock) { host = created }
            scope.launch { write(created) }
            scope.launch { read(created) }
            scope.launch { diagnostics(created) }
            scope.launch {
                val exit = captureResult({ it.message ?: "Could not await the agent process." }) { process.waitFor() }
                stop(created, (exit as? Result.Failure)?.error ?: "The agent process stopped.")
            }
            Result.Success(created)
        }
    }

    private suspend fun write(process: Host) {
        try {
            val output = process.process.outputStream
            for (frame in process.frames) {
                output.write((frame.toString() + '\n').toByteArray(Charsets.UTF_8))
                output.flush()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            stop(process, error.message ?: "Could not write to the agent process.")
        }
    }

    private fun read(process: Host) {
        try {
            process.process.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val frame = appJson.parseToJsonElement(line).jsonObject
                    val savedId = frame["sessionId"]?.jsonPrimitive?.content ?: run {
                        stop(process, "Missing conversation ID.")
                        return
                    }
                    val event = frame.getValue("event").jsonObject
                    val worker = synchronized(lock) { owners[savedId]?.takeIf { it.host === process } } ?: continue
                    when (event["type"]?.jsonPrimitive?.content) {
                        "closed" -> finish(worker)
                        "fatal" -> {
                            synchronized(lock) {
                                if (worker.failure == null) worker.failure = event["error"]?.jsonPrimitive?.content ?: "The conversation stopped."
                                worker.events.trySend(event)
                            }
                            close(worker.id)
                        }
                        else -> synchronized(lock) { if (!worker.closing) worker.events.trySend(event) }
                    }
                }
            }
            stop(process, "The agent process output closed.")
        } catch (error: Exception) {
            stop(process, error.message ?: "Could not read from the agent process.")
        }
    }

    private fun diagnostics(process: Host) {
        try {
            val buffer = CharArray(1024)
            process.process.errorStream.reader().use { reader ->
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    synchronized(lock) { process.diagnostics = (process.diagnostics + String(buffer, 0, count)).takeLast(4096) }
                }
            }
        } catch (error: Exception) {
            stop(process, error.message ?: "Could not read agent diagnostics.")
        }
    }

    private fun finish(worker: Worker) {
        synchronized(lock) {
            if (worker.finishing) return
            worker.finishing = true
            worker.closing = true
            worker.events.close()
        }
        scope.launch {
            val cleanup = captureResult({ it.message ?: "Could not release device control." }) { deviceControl.unregister(worker.owner).join() }
            synchronized(lock) {
                if (cleanup is Result.Success && owners[worker.savedId] === worker) owners.remove(worker.savedId)
                worker.finished.complete(if (cleanup is Result.Failure) cleanup else Result.Success(Unit))
            }
            stopUnusedHost()
        }
    }

    private fun stopUnusedHost() {
        val unused = synchronized(lock) {
            host?.takeIf { !it.stopping && retentions.isEmpty() && owners.isEmpty() }?.also { it.stopping = true }
        } ?: return
        shutdown(unused)
    }

    private fun stop(process: Host, message: String) {
        synchronized(lock) {
            if (process.stopping) return
            process.stopping = true
            process.failure = message + process.diagnostics.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
            owners.values.filter { it.host === process }.forEach { worker ->
                if (worker.failure == null) {
                    worker.failure = process.failure
                    worker.events.trySend(buildJsonObject { put("type", "fatal"); put("error", worker.failure) })
                }
                worker.closing = true
            }
        }
        shutdown(process)
    }

    private fun shutdown(process: Host) {
        process.frames.cancel()
        scope.launch {
            val termination = stopAgentProcess(process.process, process.group)
            if (termination is Result.Failure) {
                synchronized(lock) {
                    owners.values.filter { it.host === process }.forEach { worker ->
                        if (worker.failure == null) {
                            worker.failure = termination.error
                            worker.events.trySend(buildJsonObject { put("type", "fatal"); put("error", termination.error) })
                        }
                        worker.events.close()
                        worker.finished.complete(termination)
                    }
                    process.stopped.complete(termination)
                }
                return@launch
            }
            val owned = synchronized(lock) { owners.values.filter { it.host === process } }
            owned.forEach(::finish)
            owned.forEach { it.finished.await() }
            synchronized(lock) {
                if (host === process) host = null
                process.stopped.complete(Result.Success(Unit))
            }
        }
    }
}
