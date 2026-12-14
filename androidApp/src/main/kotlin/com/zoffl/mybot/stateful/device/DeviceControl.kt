package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.ActionDisplay
import com.zoffl.mybot.gateway.device.AdbAuthorization
import com.zoffl.mybot.gateway.device.DeviceAction
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceCommand
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

data class DeviceOwnerContext(val policy: DisplayPolicy, val cwd: String? = null)

data class DeviceOwnerStatus(val connected: Boolean, val active: Boolean, val owned: Boolean, val stopped: Boolean)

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
    private val backend: DeviceAdbBackend,
    private val credentials: ScreenCredentials,
    private val screen: ScreenStatus,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private sealed interface OwnerState {
        data object Available : OwnerState
        data class NeedsAccess(val generation: Long) : OwnerState
        data object Stopped : OwnerState
    }

    private data class RegisteredOwner(
        val context: DeviceOwnerContext,
        val status: OwnerState = OwnerState.Available,
    )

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
        val owners: Map<String, RegisteredOwner> = emptyMap(),
        val lease: Lease? = null,
    )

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
        val required = current.owners.filterValues { it.status is OwnerState.NeedsAccess && it.status.generation == transport.generation }.keys
        return if (required.isEmpty()) Readiness.NotSetUp
        else Readiness.Partial(DeviceControlSetupState(active, required))
    }

    private fun requiresSetup(transport: AdbConnectionState, setup: AdbSetupState): Boolean = when (transport.authorization) {
        AdbAuthorization.Unknown -> !setup.enabled
        AdbAuthorization.Accepted -> false
        AdbAuthorization.PairingRequired -> true
    }

    fun register(policy: DisplayPolicy, cwd: String? = null): String {
        val owner = UUID.randomUUID().toString()
        control.update { it.copy(owners = it.owners + (owner to RegisteredOwner(DeviceOwnerContext(policy, cwd)))) }
        return owner
    }

    fun ownerContext(owner: String): Result<DeviceOwnerContext, DeviceError> =
        control.value.owners[owner]?.let { Result.Success(it.context) } ?: invalidOwner()

    fun displayPolicy(owner: String): Result<DisplayPolicy, DeviceError> = ownerContext(owner).map { it.policy }

    fun resume(owner: String, policy: DisplayPolicy? = null) {
        control.update { current ->
            val registered = current.owners[owner] ?: return@update current
            val updatedContext = if (policy != null) registered.context.copy(policy = policy) else registered.context
            current.copy(owners = current.owners + (owner to registered.copy(context = updatedContext, status = OwnerState.Available)))
        }
    }

    fun finish(owner: String): Job = release(owner) {
        if (it.status is OwnerState.NeedsAccess) it.copy(status = OwnerState.Available) else it
    }

    fun unregister(owner: String): Job = release(owner) { null }

    fun stop() {
        val held = activeLease(control.value.lease) ?: return
        release(held.owner) { it.copy(status = OwnerState.Stopped) }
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

    private fun release(owner: String, ownerState: (RegisteredOwner) -> RegisteredOwner?): Job {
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

    fun ownerStatus(owner: String): Result<DeviceOwnerStatus, DeviceError> {
        val current = control.value
        val registered = current.owners[owner] ?: return invalidOwner()
        val active = activeLease(current.lease)
        return Result.Success(DeviceOwnerStatus(
            connected = connection.state.value.connected,
            active = active != null,
            owned = active?.owner == owner,
            stopped = registered.status == OwnerState.Stopped,
        ))
    }

    suspend fun execute(owner: String, command: DeviceCommand): Result<JsonElement, DeviceError> =
        executeBatch(owner, listOf(command), command.timeoutMs).map { it.single() }

    suspend fun executeBatch(owner: String, commands: List<DeviceCommand>, timeoutMs: Long): Result<List<JsonElement>, DeviceError> {
        currentCoroutineContext().ensureActive()
        val (lease, policy) = acquire(owner).getOrElse { return Result.Failure(it) }
        if (!lease.action.tryLock()) return busy()
        val operation = lease.operations.async(start = CoroutineStart.LAZY) {
            withTimeout(timeoutMs.milliseconds) {
                checkLease(lease)
                commands.map { command ->
                    withTimeout(command.timeoutMs.milliseconds) {
                        dispatch(lease, policy, command.action, command.args)
                    }.getOrElse { return@withTimeout Result.Failure(it) }
                }.let { Result.Success(it) }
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

    suspend fun scheduledIntent(args: JsonObject): Result<JsonElement, DeviceError> {
        val owner = register(DisplayPolicy.VirtualOnly)
        try {
            return execute(owner, DeviceCommand(DeviceAction.Intent, args, 45_000))
        } finally {
            withContext(NonCancellable) { unregister(owner).join() }
        }
    }

    private fun acquire(owner: String): Result<Pair<Lease.Held, DisplayPolicy>, DeviceError> {
        while (true) {
            val previous = control.value
            val registered = previous.owners[owner] ?: return invalidOwner()
            when (registered.status) {
                OwnerState.Stopped -> return Result.Failure(DeviceError("cancelled", "Device control was stopped. Send a new message to resume it."))
                OwnerState.Available, is OwnerState.NeedsAccess -> Unit
            }
            val transport = connection.state.value
            if (!transport.connected) {
                if (!requiresSetup(transport, setup.state.value)) {
                    return Result.Failure(DeviceError("adb_disconnected", "Android debugging is reconnecting."))
                }
                val updated = registered.copy(status = OwnerState.NeedsAccess(transport.generation))
                if (!control.compareAndSet(previous, previous.copy(owners = previous.owners + (owner to updated)))) continue
                return Result.Failure(DeviceError("disconnected", "Connect Android debugging in Settings to use device control."))
            }
            val policy = registered.context.policy
            when (val lease = previous.lease) {
                is Lease.Releasing -> return busy()
                is Lease.Held -> {
                    if (lease.generation != transport.generation || !lease.job.isActive) {
                        invalidate(lease)
                        continue
                    }
                    return if (lease.owner == owner) Result.Success(lease to policy) else busy()
                }
                is Lease.Invalidated -> {
                    if (lease.held.owner != owner || !lease.completion.isCompleted) return busy()
                    val held = Lease.Held(owner, transport.generation, ioDispatcher)
                    if (control.compareAndSet(previous, previous.copy(lease = held))) return Result.Success(held to policy)
                    held.job.cancel()
                }
                null -> {
                    val held = Lease.Held(owner, transport.generation, ioDispatcher)
                    if (control.compareAndSet(previous, previous.copy(lease = held))) return Result.Success(held to policy)
                    held.job.cancel()
                }
            }
        }
    }

    suspend fun requireUnlocked(owner: String): Result<Unit, DeviceError> {
        if (screen.unlocked()) {
            credentials.requireReady().handleFailure { return Result.Failure(it) }
            if (screen.unlocked()) return Result.Success(Unit)
        }
        val reserved = credentials.reserveUnlock().getOrElse { return Result.Failure(it) }
        try {
            reserved.use { draft ->
                if (!screen.unlocked()) {
                    currentCoroutineContext().ensureActive()
                    val secret = draft.copyCharacters()
                    try {
                        hiddenApps.unlockScreen(owner, DisplayPolicy.PhysicalAllowed, draft.kind, secret)
                            .handleFailure { return Result.Failure(unlockFailed()) }
                    } finally {
                        secret.fill('\u0000')
                    }
                    currentCoroutineContext().ensureActive()
                    if (!screen.unlocked()) return Result.Failure(unlockFailed())
                }
            }
            credentials.confirmUnlock().handleFailure { return Result.Failure(unlockFailed()) }
            return if (!screen.unlocked()) Result.Failure(unlockFailed()) else Result.Success(Unit)
        } finally {
            credentials.finishUnlock()
        }
    }

    private suspend fun dispatch(lease: Lease.Held, policy: DisplayPolicy, action: DeviceAction, args: JsonObject): Result<JsonElement, DeviceError> {
        checkLease(lease)
        val display = if (action == DeviceAction.Intent) {
            if (policy == DisplayPolicy.VirtualOnly || args["hidden"]?.jsonPrimitive?.boolean == true) ActionDisplay.Hidden else ActionDisplay.Physical
        } else hiddenApps.resolveDisplay(lease.owner, policy).getOrElse { return Result.Failure(it) }
        if (display == ActionDisplay.Physical) {
            requireUnlocked(lease.owner).handleFailure { return Result.Failure(it) }
        }
        checkLease(lease)
        val result = backend.execute(lease.owner, policy, display, action, args)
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

    private fun invalidOwner() = Result.Failure(DeviceError("invalid_owner", "The conversation is no longer active."))

    private fun busy() = Result.Failure(DeviceError("busy", "Another conversation or command owns device control."))

    private fun unlockFailed() = DeviceError("screen_unlock_failed", "Screen unlock was not confirmed. Replace the screen credential in Settings.")
}
