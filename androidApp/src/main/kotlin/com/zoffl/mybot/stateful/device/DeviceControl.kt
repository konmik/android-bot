package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.AdbAuthorization
import com.zoffl.mybot.gateway.device.DeviceActions
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.milliseconds

data class DeviceControlState(val active: Boolean = false, val connected: Boolean = true)

data class DeviceControlSetupState(
    val active: Boolean = false,
    val accessRequiredOwners: Set<String> = emptySet(),
)

typealias DeviceState = Readiness<DeviceControlState, DeviceControlSetupState>

class AndroidDeviceControl(
    private val connection: AdbConnection,
    private val setup: AndroidAdbSetup,
    private val hiddenApps: HiddenApps,
    private val policies: DeviceOwnerPolicies,
    private val backend: DeviceAdbBackend,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private sealed interface OwnerState {
        data object Available : OwnerState
        data class NeedsAccess(val generation: Long) : OwnerState
        data object Stopped : OwnerState
    }

    private sealed interface Lease {
        class Held(val owner: String, val generation: Long, dispatcher: CoroutineDispatcher) : Lease {
            val job = SupervisorJob()
            val operations = CoroutineScope(job + dispatcher)
            val action = Mutex()
        }

        class Invalidated(val held: Held, val completion: Job) : Lease

        class Releasing(val held: Held, val completion: Job) : Lease
    }

    private data class Control(
        val owners: Map<String, OwnerState> = emptyMap(),
        val lease: Lease? = null,
    )

    private data class BatchAction(val command: String, val args: JsonObject, val timeoutMs: Long)

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val control = MutableStateFlow(Control())
    val state: StateFlow<DeviceState> = combine(connection.state, setup.state, control, ::readiness)
        .stateIn(scope, SharingStarted.Eagerly, readiness(connection.state.value, setup.state.value, control.value))

    init {
        scope.launch {
            connection.state.collect {
                val held = control.value.lease as? Lease.Held
                val transport = connection.state.value
                if (held != null && (!transport.connected || held.generation != transport.generation)) {
                    invalidate(held)
                }
            }
        }
    }

    private fun readiness(transport: AdbConnectionState, setup: AdbSetupState, current: Control): DeviceState {
        val active = activeLease(current.lease) != null
        if (transport.connected || !requiresSetup(transport, setup)) {
            return Readiness.Ready(DeviceControlState(active, transport.connected))
        }
        val required = current.owners.filterValues { it is OwnerState.NeedsAccess && it.generation == transport.generation }.keys
        return if (required.isEmpty()) Readiness.NotSetUp
        else Readiness.Partial(DeviceControlSetupState(active, required))
    }

    private fun requiresSetup(transport: AdbConnectionState, setup: AdbSetupState): Boolean = when (transport.authorization) {
        AdbAuthorization.Unknown -> !setup.enabled
        AdbAuthorization.Accepted -> false
        AdbAuthorization.PairingRequired -> true
    }

    fun register(policy: DisplayPolicy, cwd: String? = null): String {
        val owner = policies.register(policy, cwd)
        control.update { it.copy(owners = it.owners + (owner to OwnerState.Available)) }
        return owner
    }

    fun ownerContext(owner: String): Result<DeviceOwnerContext, DeviceError> {
        if (owner !in control.value.owners) return invalidOwner()
        return policies.context(owner)
    }

    fun displayPolicy(owner: String): Result<DisplayPolicy, DeviceError> = ownerContext(owner).map { it.policy }

    fun resume(owner: String, policy: DisplayPolicy? = null) {
        if (policy != null) policies.update(owner, policy)
        control.update { if (owner in it.owners) it.copy(owners = it.owners + (owner to OwnerState.Available)) else it }
    }

    fun finish(owner: String): Job = release(owner) { if (it is OwnerState.NeedsAccess) OwnerState.Available else it }

    fun unregister(owner: String): Job {
        val completion = release(owner) { null }
        policies.remove(owner)
        return completion
    }

    fun stop() {
        val held = activeLease(control.value.lease) ?: return
        release(held.owner) { OwnerState.Stopped }
    }

    private fun activeLease(lease: Lease?): Lease.Held? = when (lease) {
        is Lease.Held -> lease
        is Lease.Invalidated -> lease.held
        is Lease.Releasing, null -> null
    }

    private fun invalidate(held: Lease.Held) {
        while (true) {
            val previous = control.value
            if (previous.lease !== held) return
            val cleanup = scope.launch(start = CoroutineStart.LAZY) {
                held.job.cancelAndJoin()
                backend.forget(held.owner)
            }
            val invalidated = Lease.Invalidated(held, cleanup)
            if (!control.compareAndSet(previous, previous.copy(lease = invalidated))) {
                cleanup.cancel()
                continue
            }
            backend.forget(held.owner)
            held.job.cancel()
            cleanup.start()
            return
        }
    }

    private fun release(owner: String, ownerState: (OwnerState) -> OwnerState?): Job {
        while (true) {
            val previous = control.value
            val nextOwner = previous.owners[owner]?.let(ownerState)
            val owners = if (nextOwner == null) previous.owners - owner else previous.owners + (owner to nextOwner)
            val held = activeLease(previous.lease)
            when (val lease = previous.lease) {
                is Lease.Held, is Lease.Invalidated -> if (held != null && held.owner == owner) {
                    lateinit var releasing: Lease.Releasing
                    val cleanup = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            if (lease is Lease.Invalidated) lease.completion.join()
                            held.job.cancelAndJoin()
                            hiddenApps.release(owner)
                            backend.forget(owner)
                        } finally {
                            control.update { if (it.lease === releasing) it.copy(lease = null) else it }
                        }
                    }
                    releasing = Lease.Releasing(held, cleanup)
                    if (!control.compareAndSet(previous, previous.copy(owners = owners, lease = releasing))) {
                        cleanup.cancel()
                        continue
                    }
                    backend.forget(owner)
                    held.job.cancel()
                    cleanup.start()
                    return cleanup
                }
                is Lease.Releasing -> if (lease.held.owner == owner) {
                    if (control.compareAndSet(previous, previous.copy(owners = owners))) return lease.completion
                    continue
                }
                null -> Unit
            }
            if (control.compareAndSet(previous, previous.copy(owners = owners))) return Job().apply { complete() }
        }
    }

    suspend fun execute(request: DeviceRequest): Result<JsonElement, DeviceError> {
        currentCoroutineContext().ensureActive()
        displayPolicy(request.owner).handleFailure { return Result.Failure(it) }
        if (request.command == "status") {
            val current = control.value
            return Result.Success(buildJsonObject {
                put("connected", connection.state.value.connected)
                put("active", activeLease(current.lease) != null)
                put("owned", activeLease(current.lease)?.owner == request.owner)
                put("stopped", current.owners[request.owner] == OwnerState.Stopped)
            })
        }
        if (request.command == "release") {
            finish(request.owner).join()
            return Result.Success(buildJsonObject { put("released", true) })
        }
        return operate(request)
    }

    suspend fun scheduledIntent(args: JsonObject): Result<JsonElement, DeviceError> {
        val owner = register(DisplayPolicy.VirtualOnly)
        try {
            return operate(DeviceRequest("scheduled-intent", owner, "intent", args, 45_000))
        } finally {
            withContext(NonCancellable) { unregister(owner).join() }
        }
    }

    private fun acquire(owner: String): Result<Lease.Held, DeviceError> {
        while (true) {
            val previous = control.value
            when (previous.owners[owner]) {
                null -> return invalidOwner()
                OwnerState.Stopped -> return Result.Failure(DeviceError("cancelled", "Device control was stopped. Send a new message to resume it."))
                OwnerState.Available, is OwnerState.NeedsAccess -> Unit
            }
            val transport = connection.state.value
            if (!transport.connected) {
                if (!requiresSetup(transport, setup.state.value)) {
                    return Result.Failure(DeviceError("adb_disconnected", "Android debugging is reconnecting."))
                }
                if (!control.compareAndSet(previous, previous.copy(owners = previous.owners + (owner to OwnerState.NeedsAccess(transport.generation))))) continue
                return Result.Failure(DeviceError("disconnected", "Connect Android debugging in Settings to use device control."))
            }
            when (val lease = previous.lease) {
                is Lease.Releasing -> return busy()
                is Lease.Held -> {
                    if (lease.generation != transport.generation || !lease.job.isActive) {
                        invalidate(lease)
                        continue
                    }
                    return if (lease.owner == owner) Result.Success(lease) else busy()
                }
                is Lease.Invalidated -> {
                    if (lease.held.owner != owner || !lease.completion.isCompleted) return busy()
                    val held = Lease.Held(owner, transport.generation, ioDispatcher)
                    if (control.compareAndSet(previous, previous.copy(lease = held))) return Result.Success(held)
                    held.job.cancel()
                }
                null -> {
                    val held = Lease.Held(owner, transport.generation, ioDispatcher)
                    if (control.compareAndSet(previous, previous.copy(lease = held))) return Result.Success(held)
                    held.job.cancel()
                }
            }
        }
    }

    private suspend fun operate(request: DeviceRequest): Result<JsonElement, DeviceError> {
        if (request.timeoutMs !in 1..120_000) return invalidArguments("timeoutMs must be between 1 and 120000.")
        val policy = displayPolicy(request.owner).getOrElse { return Result.Failure(it) }
        val batch = if (request.command == "batch") parseBatch(request, policy).getOrElse { return Result.Failure(it) } else null
        if (batch == null) DeviceActions.validate(policy, request.command, request.args).handleFailure { return Result.Failure(it) }
        val lease = acquire(request.owner).getOrElse { return Result.Failure(it) }
        if (!lease.action.tryLock()) return busy()
        val operation = lease.operations.async(start = CoroutineStart.LAZY) {
            withTimeout(request.timeoutMs.milliseconds) {
                checkLease(lease)
                if (batch == null) dispatch(lease, request.command, request.args)
                else {
                    val results = mutableListOf<JsonElement>()
                    for (action in batch) {
                        val result = withTimeout(action.timeoutMs.milliseconds) { dispatch(lease, action.command, action.args) }
                            .getOrElse { return@withTimeout Result.Failure(it) }
                        results += buildJsonObject { put("command", action.command); put("result", result) }
                    }
                    Result.Success(buildJsonObject { put("results", JsonArray(results)) })
                }
            }
        }
        try {
            currentCoroutineContext().ensureActive()
            operation.start()
            return operation.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            val transport = connection.state.value
            if (!transport.connected || transport.generation != lease.generation) {
                return Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
            }
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                operation.cancelAndJoin()
                lease.action.unlock()
            }
        }
    }

    private suspend fun dispatch(lease: Lease.Held, command: String, args: JsonObject): Result<JsonElement, DeviceError> {
        checkLease(lease)
        val result = backend.execute(lease.owner, command, args)
        checkLease(lease)
        return result
    }

    private suspend fun checkLease(lease: Lease.Held) {
        val transport = connection.state.value
        if (!transport.connected || transport.generation != lease.generation) invalidate(lease)
        if (control.value.lease !== lease) lease.job.cancel()
        lease.job.ensureActive()
        currentCoroutineContext().ensureActive()
    }

    private fun parseBatch(request: DeviceRequest, policy: DisplayPolicy): Result<List<BatchAction>, DeviceError> {
        val actions = request.args["actions"] as? JsonArray ?: return invalidArguments("batch requires an actions array.")
        if (actions.size !in 1..22) return invalidArguments("A batch requires between 1 and 22 actions.")
        val parsed = mutableListOf<BatchAction>()
        var duration = 0L
        for (value in actions) {
            val action = value as? JsonObject ?: return invalidArguments("Each batch action must be an object.")
            val command = (action["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return invalidArguments("Each batch action requires a command.")
            val args = if ("args" in action) action["args"] as? JsonObject ?: return invalidArguments("Action args must be an object.") else buildJsonObject {}
            val timeout = if ("timeoutMs" in action) (action["timeoutMs"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                ?: return invalidArguments("Action timeoutMs must be an integer.") else 10_000L
            if (timeout !in 1..120_000) return invalidArguments("Action timeoutMs must be between 1 and 120000.")
            duration += timeout
            if (duration > request.timeoutMs) return invalidArguments("Batch action timeouts exceed the batch timeout.")
            DeviceActions.validate(policy, command, args).handleFailure { return Result.Failure(it) }
            parsed += BatchAction(command, args, timeout)
        }
        return Result.Success(parsed)
    }

    private fun invalidOwner() = Result.Failure(DeviceError("invalid_owner", "The conversation is no longer active."))

    private fun busy() = Result.Failure(DeviceError("busy", "Another conversation or command owns device control."))

    private fun invalidArguments(message: String) = Result.Failure(DeviceError("invalid_arguments", message))
}
