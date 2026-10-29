package com.zoffl.mybot.device

import android.content.Context
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object DeviceControl {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val actionLock = Mutex()
    private data class Owner(var policy: DisplayPolicy, var active: Boolean = true)
    private val owners = mutableMapOf<String, Owner>()
    private val jobs = mutableMapOf<String, Pair<String, Job>>()
    private var holder: String? = null
    private var cleanup: Job? = null
    private var backend: DeviceBackend? = null
    private var adbObserver: Job? = null
    private val mutableConnected = MutableStateFlow(false)
    private val mutableActive = MutableStateFlow(false)
    private val mutableAccessRequiredOwners = MutableStateFlow<Set<String>>(emptySet())
    val connected = mutableConnected.asStateFlow()
    val active = mutableActive.asStateFlow()
    val accessRequiredOwners = mutableAccessRequiredOwners.asStateFlow()

    internal fun initialize(context: Context, deviceBackend: DeviceAdbBackend) = synchronized(lock) {
        backend = deviceBackend
        AdbSetup.start(context)
        if (adbObserver == null) adbObserver = scope.launch {
            AdbConnection.connected.collect { connected ->
                synchronized(lock) {
                    mutableConnected.value = connected
                    if (connected) mutableAccessRequiredOwners.value = emptySet()
                    else {
                        owners.keys.forEach { backend?.forget(it) }
                        jobs.values.forEach { it.second.cancel() }
                        holder = null
                        mutableActive.value = jobs.isNotEmpty()
                    }
                }
            }
        }
    }

    fun start(context: Context): File {
        AdbSetup.start(context)
        return File(context.filesDir, "device-control").apply { mkdirs() }
    }

    fun register(policy: DisplayPolicy): String = synchronized(lock) {
        UUID.randomUUID().toString().also { owners[it] = Owner(policy) }
    }

    fun displayPolicy(owner: String): DisplayPolicy = synchronized(lock) {
        owners[owner]?.policy ?: throw DeviceFailure("invalid_owner", "The conversation is no longer active.")
    }

    fun resume(owner: String, policy: DisplayPolicy? = null) = synchronized(lock) {
        owners[owner]?.let {
            if (policy != null) it.policy = policy
            it.active = true
        }
    }

    fun finish(owner: String): Job = synchronized(lock) {
        cancelOwner(owner)
    }

    fun unregister(owner: String) = synchronized(lock) {
        owners.remove(owner)
        mutableAccessRequiredOwners.value -= owner
        cancelOwner(owner)
    }

    fun stop() = synchronized(lock) {
        val stopped = jobs.values.map { it.first }.toSet() + listOfNotNull(holder)
        stopped.forEach { owner -> owners[owner]?.active = false; cancelOwner(owner) }
    }

    fun attach(service: DeviceBackend) = synchronized(lock) {
        if (backend is DeviceAdbBackend) return@synchronized
        backend = service
        mutableConnected.value = true
        mutableAccessRequiredOwners.value = emptySet()
    }

    fun detach(service: DeviceBackend) = synchronized(lock) {
        if (backend === service) {
            owners.keys.forEach(service::forget)
            backend = null
            mutableConnected.value = false
            jobs.values.forEach { it.second.cancel() }
            holder = null
            mutableActive.value = jobs.isNotEmpty()
        }
    }

    private fun cancelOwner(owner: String): Job {
        backend?.forget(owner)
        val cancelled = jobs.values.filter { it.first == owner }.map { it.second }
        cancelled.forEach { it.cancel() }
        if (holder == owner) holder = null
        mutableActive.value = holder != null || jobs.isNotEmpty()
        val previous = cleanup
        val released = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            cancelled.joinAll()
            HiddenApps.release(owner)
        }
        cleanup = released
        released.start()
        return released
    }

    suspend fun scheduledIntent(args: JsonObject, beforeLaunch: suspend () -> Unit) {
        if (withTimeoutOrNull(15.seconds) { connected.first { it } } != true) {
            throw DeviceFailure("disconnected", "Connect ADB in Settings to launch scheduled activities.")
        }
        val owner = register(DisplayPolicy.VirtualOnly)
        try {
            beforeLaunch()
            execute(DeviceRequest(UUID.randomUUID().toString(), owner, "intent", args))
        } finally { unregister(owner) }
    }

    internal suspend fun execute(request: DeviceRequest) = coroutineScope {
        val owner = request.owner
        val released = synchronized(lock) {
            if (owner !in owners) throw DeviceFailure("invalid_owner", "The conversation is no longer active.")
            if (request.command == "status") return@coroutineScope buildJsonObject {
                put("connected", mutableConnected.value)
                put("adbConnected", AdbConnection.connected.value)
                put("active", mutableActive.value)
                put("held", holder == owner)
                put("busy", holder != null && holder != owner)
                put("stopped", owners[owner]?.active != true)
            }
            if (owners[owner]?.active != true) throw DeviceFailure("stopped", "Device control was stopped. Send a new message to resume.")
            if (holder != null && holder != owner) throw DeviceFailure("busy", "Another conversation controls the device.")
            if (request.command == "release") {
                cancelOwner(owner)
            } else null
        }
        if (released != null) {
            released.join()
            return@coroutineScope buildJsonObject { put("released", true) }
        }
        while (true) {
            synchronized(lock) { cleanup }?.join()
            val ready = synchronized(lock) {
                if (cleanup?.isCompleted == false) false
                else {
                    if (!actionLock.tryLock()) throw DeviceFailure("busy", "A device command is still running.")
                    true
                }
            }
            if (ready) break
        }
        val job = coroutineContext[Job]!!
        val key = UUID.randomUUID().toString()
        try {
            val service = synchronized(lock) {
                if (cleanup?.isCompleted == false) throw DeviceFailure("busy", "Device control is being released.")
                if (owners[owner]?.active != true) throw DeviceFailure("stopped", "The conversation cannot control the device.")
                if (holder != null && holder != owner) throw DeviceFailure("busy", "Another conversation controls the device.")
                val connected = backend?.takeIf { mutableConnected.value } ?: run {
                    mutableAccessRequiredOwners.value += owner
                    throw DeviceFailure("disconnected", "Connect ADB in Settings to control the phone.")
                }
                holder = owner
                jobs[key] = owner to job
                mutableActive.value = true
                connected
            }
            if (request.command == "batch") {
                val actions = request.args["actions"] as? JsonArray
                    ?: throw DeviceFailure("invalid_arguments", "batch requires actions")
                if (actions.size !in 1..32) throw DeviceFailure("invalid_arguments", "batch requires 1 to 32 actions")
                val parsed = actions.map { value ->
                    val action = value as? JsonObject ?: throw DeviceFailure("invalid_arguments", "Invalid batch action")
                    val command = (action["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (command !in batchCommands) throw DeviceFailure("invalid_arguments", "Unsupported batch action")
                    val args = action["args"]?.let { it as? JsonObject
                        ?: throw DeviceFailure("invalid_arguments", "Action args must be an object") } ?: buildJsonObject {}
                    val timeout = action["timeoutMs"]?.let { value ->
                        (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
                            ?: throw DeviceFailure("invalid_arguments", "Invalid action timeout")
                    } ?: 10000L
                    if (timeout !in 1..120000) throw DeviceFailure("invalid_arguments", "Invalid action timeout")
                    Triple(command!!, args, timeout)
                }
                parsed.forEach { (command, args, _) -> DeviceActions.validate(displayPolicy(owner), command, args) }
                val results = buildJsonArray {
                    for ((command, args, timeout) in parsed) {
                        currentCoroutineContext().ensureActive()
                        val result = withTimeout(timeout.milliseconds) { service.execute(owner, command, args) }
                        add(buildJsonObject { put("command", command); put("result", result) })
                    }
                }
                buildJsonObject { put("results", results) }
            } else {
                DeviceActions.validate(displayPolicy(owner), request.command, request.args)
                service.execute(owner, request.command, request.args)
            }
        } finally {
            synchronized(lock) {
                if (owners[owner]?.active != true || holder != owner) backend?.forget(owner)
                jobs.remove(key)
                mutableActive.value = holder != null || jobs.isNotEmpty()
            }
            actionLock.unlock()
        }
    }

    private val batchCommands = setOf("tap", "long-press", "swipe", "type", "editor-action", "press", "intent", "wait", "screenshot")
}
