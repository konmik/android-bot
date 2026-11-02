package com.zoffl.mybot.stateful.device

import kotlinx.coroutines.flow.StateFlow
import android.content.Context
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.getOrElse
import kotlin.IgnorableReturnValue
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.zoffl.mybot.gateway.device.DeviceActions
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceBackend
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.service.device.DeviceSocketServer

data class DeviceControlState(val active: Boolean = false)

data class DeviceControlSetupState(
    val active: Boolean = false,
    val accessRequiredOwners: Set<String> = emptySet(),
)

typealias DeviceState = Readiness<DeviceControlState, DeviceControlSetupState>

interface DeviceControl {
    val state: StateFlow<DeviceState>
    fun initialize(context: Context, deviceBackend: DeviceAdbBackend)
    fun configure(server: DeviceSocketServer)
    fun start(context: Context): Result<File, String>
    fun register(policy: DisplayPolicy): String
    fun displayPolicy(owner: String): Result<DisplayPolicy, DeviceError>
    fun resume(owner: String, policy: DisplayPolicy? = null)
    @IgnorableReturnValue
    fun finish(owner: String): Job
    @IgnorableReturnValue
    fun unregister(owner: String): Job
    fun stop()
    fun attach(service: DeviceBackend)
    fun detach(service: DeviceBackend)
    suspend fun scheduledIntent(args: JsonObject, beforeLaunch: suspend () -> Result<Unit, DeviceError>): Result<Unit, DeviceError>
    suspend fun execute(request: DeviceRequest): Result<JsonElement, DeviceError>
}

class AndroidDeviceControl(
    private val connection: AdbConnection,
    private val setup: AdbSetup,
    private val hiddenApps: HiddenApps,
    private val policies: DeviceOwnerPolicies,
    ioDispatcher: CoroutineDispatcher,
) : DeviceControl {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = Any()
    private val actionLock = Mutex()
    private data class Owner(var active: Boolean = true)
    private val owners = mutableMapOf<String, Owner>()
    private val jobs = mutableMapOf<String, Pair<String, Job>>()
    private var holder: String? = null
    private var cleanup: Job? = null
    private var backend: DeviceBackend? = null
    private var socketServer: DeviceSocketServer? = null
    private var adbObserver: Job? = null
    private val mutableState = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
    override val state = mutableState.asStateFlow()

    override fun initialize(context: Context, deviceBackend: DeviceAdbBackend) = synchronized(lock) {
        backend = deviceBackend
        setup.start(context)
        if (adbObserver == null) adbObserver = scope.launch {
            connection.state.map { it.connected }.distinctUntilChanged().collect { connected ->
                synchronized(lock) {
                    if (!connected) {
                        owners.keys.forEach { backend?.forget(it) }
                        jobs.values.forEach { it.second.cancel() }
                        holder = null
                    }
                    if (connected) mutableState.value = Readiness.Ready(DeviceControlState(holder != null || jobs.isNotEmpty()))
                    else publishDisconnected()
                }
            }
        }
    }

    override fun configure(server: DeviceSocketServer) = synchronized(lock) { socketServer = server }

    override fun start(context: Context): Result<File, String> {
        setup.start(context)
        val server = synchronized(lock) { socketServer } ?: return Result.Failure("Device control has not started.")
        return server.start(context)
    }

    override fun register(policy: DisplayPolicy): String = synchronized(lock) {
        policies.register(policy).also { owners[it] = Owner() }
    }

    override fun displayPolicy(owner: String): Result<DisplayPolicy, DeviceError> = policies.policy(owner)

    override fun resume(owner: String, policy: DisplayPolicy?) {
        synchronized(lock) {
            owners[owner]?.let {
                if (policy != null) policies.update(owner, policy)
                it.active = true
            }
        }
    }

    @IgnorableReturnValue
    override fun finish(owner: String): Job = synchronized(lock) {
        cancelOwner(owner)
    }

    @IgnorableReturnValue
    override fun unregister(owner: String): Job = synchronized(lock) {
        owners.remove(owner)
        policies.remove(owner)
        val current = mutableState.value
        if (current is Readiness.Partial) mutableState.value = disconnectedState(current.state.active, current.state.accessRequiredOwners - owner)
        cancelOwner(owner)
    }

    override fun stop() = synchronized(lock) {
        val stopped = jobs.values.map { it.first }.toSet() + listOfNotNull(holder)
        stopped.forEach { owner -> owners[owner]?.active = false; cancelOwner(owner) }
    }

    override fun attach(service: DeviceBackend) = synchronized(lock) {
        if (backend is DeviceAdbBackend) return@synchronized
        backend = service
        mutableState.value = Readiness.Ready(DeviceControlState(holder != null || jobs.isNotEmpty()))
    }

    override fun detach(service: DeviceBackend) = synchronized(lock) {
        if (backend === service) {
            owners.keys.forEach(service::forget)
            backend = null
            jobs.values.forEach { it.second.cancel() }
            holder = null
            publishDisconnected()
        }
    }

    @IgnorableReturnValue
    private fun cancelOwner(owner: String): Job {
        backend?.forget(owner)
        val cancelled = jobs.values.filter { it.first == owner }.map { it.second }
        cancelled.forEach { it.cancel() }
        if (holder == owner) holder = null
        publishActivity()
        val previous = cleanup
        val released = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            cancelled.joinAll()
            hiddenApps.release(owner)
        }
        cleanup = released
        released.start()
        return released
    }

    override suspend fun scheduledIntent(args: JsonObject, beforeLaunch: suspend () -> Result<Unit, DeviceError>): Result<Unit, DeviceError> {
        if (withTimeoutOrNull(15.seconds) { state.first { it is Readiness.Ready } } == null) {
            return Result.Failure(DeviceError("disconnected", "Connect ADB in Settings to launch scheduled activities."))
        }
        val owner = register(DisplayPolicy.VirtualOnly)
        try {
            beforeLaunch().handleFailure { return Result.Failure(it) }
            execute(DeviceRequest(UUID.randomUUID().toString(), owner, "intent", args)).handleFailure { return Result.Failure(it) }
            return Result.Success(Unit)
        } finally { unregister(owner) }
    }

    override suspend fun execute(request: DeviceRequest): Result<JsonElement, DeviceError> = coroutineScope {
        val owner = request.owner
        val released = synchronized(lock) {
            if (owner !in owners) return@coroutineScope Result.Failure(DeviceError("invalid_owner", "The conversation is no longer active."))
            if (request.command == "status") return@coroutineScope Result.Success(buildJsonObject {
                when (val current = mutableState.value) {
                    is Readiness.Ready -> { put("connected", true); put("active", current.state.active) }
                    is Readiness.Partial -> { put("connected", false); put("active", current.state.active) }
                    Readiness.Loading, Readiness.NotSetUp -> { put("connected", false); put("active", false) }
                }
                put("adbConnected", connection.state.value.connected)
                put("held", holder == owner)
                put("busy", holder != null && holder != owner)
                put("stopped", !owners.getValue(owner).active)
            })
            if (!owners.getValue(owner).active) return@coroutineScope Result.Failure(DeviceError("stopped", "Device control was stopped. Send a new message to resume."))
            if (holder != null && holder != owner) return@coroutineScope Result.Failure(DeviceError("busy", "Another conversation controls the device."))
            if (request.command == "release") {
                cancelOwner(owner)
            } else null
        }
        if (released != null) {
            released.join()
            return@coroutineScope Result.Success(buildJsonObject { put("released", true) })
        }
        while (true) {
            synchronized(lock) { cleanup }?.join()
            val ready = synchronized(lock) {
                if (cleanup?.isCompleted == false) false
                else {
                    if (!actionLock.tryLock()) return@coroutineScope Result.Failure(DeviceError("busy", "A device command is still running."))
                    true
                }
            }
            if (ready) break
        }
        val job = coroutineContext[Job]!!
        val key = UUID.randomUUID().toString()
        try {
            val service = synchronized(lock) {
                if (cleanup?.isCompleted == false) return@coroutineScope Result.Failure(DeviceError("busy", "Device control is being released."))
                if (owners[owner]?.active != true) return@coroutineScope Result.Failure(DeviceError("stopped", "The conversation cannot control the device."))
                if (holder != null && holder != owner) return@coroutineScope Result.Failure(DeviceError("busy", "Another conversation controls the device."))
                val connected = when (val current = mutableState.value) {
                    is Readiness.Ready -> backend
                        ?: return@coroutineScope Result.Failure(DeviceError("disconnected", "Device control has stopped."))
                    is Readiness.Partial -> {
                        mutableState.value = Readiness.Partial(current.state.copy(accessRequiredOwners = current.state.accessRequiredOwners + owner))
                        return@coroutineScope Result.Failure(DeviceError("disconnected", "Connect ADB in Settings to control the phone."))
                    }
                    Readiness.Loading, Readiness.NotSetUp -> {
                        mutableState.value = Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf(owner)))
                        return@coroutineScope Result.Failure(DeviceError("disconnected", "Connect ADB in Settings to control the phone."))
                    }
                }
                holder = owner
                jobs[key] = owner to job
                mutableState.value = Readiness.Ready(DeviceControlState(active = true))
                connected
            }
            if (request.command == "batch") {
                val actions = request.args["actions"] as? JsonArray
                    ?: return@coroutineScope Result.Failure(DeviceError("invalid_arguments", "batch requires actions"))
                if (actions.size !in 1..32) return@coroutineScope Result.Failure(DeviceError("invalid_arguments", "batch requires 1 to 32 actions"))
                val parsed = actions.map { value ->
                    val action = value as? JsonObject ?: return@coroutineScope Result.Failure(DeviceError("invalid_arguments", "Invalid batch action"))
                    val command = (action["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (command !in batchCommands) return@coroutineScope Result.Failure(DeviceError("invalid_arguments", "Unsupported batch action"))
                    val args = action["args"]?.let { it as? JsonObject
                        ?: return@coroutineScope Result.Failure(DeviceError("invalid_arguments", "Action args must be an object")) } ?: buildJsonObject {}
                    val timeout = action["timeoutMs"]?.let { value ->
                        (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
                            ?: return@coroutineScope Result.Failure(DeviceError("invalid_arguments", "Invalid action timeout"))
                    } ?: 10000L
                    if (timeout !in 1..120000) return@coroutineScope Result.Failure(DeviceError("invalid_arguments", "Invalid action timeout"))
                    Triple(command!!, args, timeout)
                }
                val policy = displayPolicy(owner).getOrElse { return@coroutineScope Result.Failure(it) }
                parsed.forEach { (command, args, _) -> DeviceActions.validate(policy, command, args).handleFailure { return@coroutineScope Result.Failure(it) } }
                val results = mutableListOf<JsonElement>()
                for ((command, args, timeout) in parsed) {
                    currentCoroutineContext().ensureActive()
                    val result = withTimeout(timeout.milliseconds) { service.execute(owner, command, args) }
                        .getOrElse { return@coroutineScope Result.Failure(it) }
                    results.add(buildJsonObject { put("command", command); put("result", result) })
                }
                Result.Success(buildJsonObject { put("results", JsonArray(results)) })
            } else {
                val policy = displayPolicy(owner).getOrElse { return@coroutineScope Result.Failure(it) }
                DeviceActions.validate(policy, request.command, request.args).handleFailure { return@coroutineScope Result.Failure(it) }
                service.execute(owner, request.command, request.args)
            }
        } finally {
            finishAction(owner, key)
            actionLock.unlock()
        }
    }

    private fun finishAction(owner: String, key: String) {
        synchronized(lock) {
            if (owners[owner]?.active != true || holder != owner) backend?.forget(owner)
            jobs.remove(key)
            publishActivity()
        }
    }

    private fun disconnectedState(active: Boolean, requiredOwners: Set<String>): DeviceState =
        if (active || requiredOwners.isNotEmpty()) Readiness.Partial(DeviceControlSetupState(active, requiredOwners)) else Readiness.NotSetUp

    private fun publishDisconnected() {
        val requiredOwners = when (val current = mutableState.value) {
            is Readiness.Partial -> current.state.accessRequiredOwners
            is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> emptySet()
        }
        mutableState.value = disconnectedState(jobs.isNotEmpty(), requiredOwners)
    }

    private fun publishActivity() {
        val active = holder != null || jobs.isNotEmpty()
        mutableState.value = when (val current = mutableState.value) {
            is Readiness.Ready -> Readiness.Ready(current.state.copy(active = active))
            is Readiness.Partial -> disconnectedState(active, current.state.accessRequiredOwners)
            Readiness.Loading, Readiness.NotSetUp -> disconnectedState(active, emptySet())
        }
    }

    private val batchCommands = setOf("tap", "long-press", "swipe", "type", "editor-action", "press", "intent", "wait", "screenshot")
}
