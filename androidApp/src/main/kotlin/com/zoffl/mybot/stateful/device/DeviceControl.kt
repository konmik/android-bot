package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.ActionDisplay
import com.zoffl.mybot.gateway.device.AdbAuthorization
import com.zoffl.mybot.gateway.device.BatchStep
import com.zoffl.mybot.gateway.device.BatchStepResult
import com.zoffl.mybot.gateway.device.ControlStep
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceResult
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.device.InputLeaseGrant
import com.zoffl.mybot.gateway.device.IntentLaunchSpec
import com.zoffl.mybot.gateway.device.controlStepCommand
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.stateful
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

data class DeviceOwnerContext(val policy: DisplayPolicy, val cwd: String? = null)

data class DeviceOwnerStatus(val connected: Boolean, val active: Boolean, val owned: Boolean, val stopped: Boolean)

data class DeviceControlState(val active: Boolean = false, val connected: Boolean = true)

data class DeviceControlSetupState(val active: Boolean = false, val accessRequiredOwners: Set<String> = emptySet())

typealias DeviceState = Readiness<DeviceControlState, DeviceControlSetupState>

class AndroidDeviceControl(
    private val connection: AdbConnection,
    private val setup: AndroidAdbSetup,
    private val hiddenApps: HiddenApps,
    private val backend: DeviceAdbBackend,
    private val inputLeases: AdbInputLeases,
    private val credentials: ScreenCredentials,
    dispatchers: AppDispatchers,
) {
    private sealed interface OwnerState {
        data object Available : OwnerState
        data class NeedsAccess(val generation: Long) : OwnerState
        data object Stopped : OwnerState
    }

    private data class RegisteredOwner(val context: DeviceOwnerContext, val status: OwnerState = OwnerState.Available)

    private sealed interface LeaseState {
        val leaseId: Long
        val owner: String
        val generation: Long
        data class Held(override val leaseId: Long, override val owner: String, override val generation: Long) : LeaseState
        data class Invalidated(override val leaseId: Long, override val owner: String, override val generation: Long) : LeaseState
        data class Releasing(override val leaseId: Long, override val owner: String, override val generation: Long) : LeaseState
    }

    private data class ControlSnapshot(val owners: Map<String, RegisteredOwner> = emptyMap(), val lease: LeaseState? = null)

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val leaseSequence = AtomicLong(0L)
    private val control = AtomicReference(ControlSnapshot())
    private val runtimeLock = Any()
    private val actionLock = Mutex()
    private var activeLeaseId = 0L
    private var activeOperation: Job? = null
    private var activeCleanup: Job? = null

    private val stateful: Stateful<DeviceState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = readiness(connection.state.value, setup.state.value, control.get()),
        reduce = { (transport, setupState) -> readiness(transport, setupState, control.get()) },
        combined = combine(connection.state, setup.state, ::Pair),
    )
    val state: StateFlow<DeviceState> = stateful.state

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.state.collect { transport ->
                val held = control.get().lease as? LeaseState.Held ?: return@collect
                if (transport !is AdbConnectionState.Connected || held.generation != transport.generation) {
                    invalidate(held)
                }
            }
        }
    }

    private fun updateControl(transform: (ControlSnapshot) -> ControlSnapshot): ControlSnapshot {
        val updated = control.updateAndGet(transform)
        stateful.update { readiness(connection.state.value, setup.state.value, control.get()) }
        return updated
    }

    private fun readiness(transport: AdbConnectionState, setup: AdbSetupState, current: ControlSnapshot): DeviceState {
        val connected = transport is AdbConnectionState.Connected
        val active = current.lease is LeaseState.Held || current.lease is LeaseState.Invalidated
        if (connected || !requiresSetup(transport, setup)) return Readiness.Ready(DeviceControlState(active, connected))
        val required = current.owners.filterValues { it.status is OwnerState.NeedsAccess && it.status.generation == transport.generation }.keys
        return if (required.isEmpty()) Readiness.NotSetUp else Readiness.Partial(DeviceControlSetupState(active, required))
    }

    private fun requiresSetup(transport: AdbConnectionState, setup: AdbSetupState): Boolean = when (transport.authorization) {
        AdbAuthorization.Unknown -> !setup.enabled
        AdbAuthorization.Accepted -> false
        AdbAuthorization.PairingRequired -> true
    }

    fun register(policy: DisplayPolicy, cwd: String? = null): String {
        val owner = UUID.randomUUID().toString()
        updateControl { it.copy(owners = it.owners + (owner to RegisteredOwner(DeviceOwnerContext(policy, cwd)))) }
        return owner
    }

    fun ownerContext(owner: String): Result<DeviceOwnerContext, DeviceError> =
        control.get().owners[owner]?.let { Result.Success(it.context) } ?: invalidOwner()

    fun displayPolicy(owner: String): Result<DisplayPolicy, DeviceError> = ownerContext(owner).map { it.policy }

    fun resume(owner: String, policy: DisplayPolicy? = null) {
        updateControl { current ->
            val registered = current.owners[owner] ?: return@updateControl current
            val updated = if (policy != null) registered.context.copy(policy = policy) else registered.context
            current.copy(owners = current.owners + (owner to registered.copy(context = updated, status = OwnerState.Available)))
        }
    }

    suspend fun finish(owner: String) {
        release(owner) { if (it.status is OwnerState.NeedsAccess) it.copy(status = OwnerState.Available) else it }
    }

    suspend fun unregister(owner: String) {
        release(owner) { null }
    }

    fun stop() {
        val lease = control.get().lease
        val owner = when (lease) {
            is LeaseState.Held -> lease.owner
            is LeaseState.Invalidated -> lease.owner
            else -> return
        }
        scope.launch { release(owner) { it.copy(status = OwnerState.Stopped) } }
    }

    fun ownerStatus(owner: String): Result<DeviceOwnerStatus, DeviceError> {
        val snapshot = control.get()
        val registered = snapshot.owners[owner] ?: return invalidOwner()
        val lease = snapshot.lease
        val activeOwner = when (lease) {
            is LeaseState.Held -> lease.owner
            is LeaseState.Invalidated -> lease.owner
            else -> null
        }
        return Result.Success(DeviceOwnerStatus(
            connected = connection.state.value is AdbConnectionState.Connected,
            active = activeOwner != null,
            owned = activeOwner == owner,
            stopped = registered.status == OwnerState.Stopped,
        ))
    }

    suspend fun executeStep(owner: String, step: ControlStep, display: ActionDisplay, timeoutMs: Long): Result<DeviceResult, DeviceError> =
        executeBatch(owner, listOf(BatchStep(step, display == ActionDisplay.Hidden, timeoutMs)), timeoutMs).map { it.single().result }

    suspend fun executeBatch(owner: String, steps: List<BatchStep>, timeoutMs: Long): Result<List<BatchStepResult>, DeviceError> {
        currentCoroutineContext().ensureActive()
        val (held, policy) = acquire(owner).getOrElse { return Result.Failure(it) }
        if (!actionLock.tryLock()) return busy()
        val operation = scope.async(start = CoroutineStart.LAZY) {
            withTimeout(timeoutMs.milliseconds) {
                checkLease(held)
                steps.map { item ->
                    val outcome = withTimeout(item.timeoutMs.milliseconds) {
                        val requestedDisplay = if (item.hidden == false) ActionDisplay.Physical else ActionDisplay.Hidden
                        dispatch(held, policy, item.step, requestedDisplay)
                    }.getOrElse { return@withTimeout Result.Failure(it) }
                    BatchStepResult(controlStepCommand(item.step), outcome)
                }.let { Result.Success(it) }
            }
        }
        synchronized(runtimeLock) {
            if (control.get().lease != held) {
                operation.cancel()
                actionLock.unlock()
                return Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
            }
            activeLeaseId = held.leaseId
            activeOperation = operation
        }
        try {
            currentCoroutineContext().ensureActive()
            operation.start()
            return operation.await()
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            return Result.Failure(DeviceError("timeout", "The device command timed out."))
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            val transport = connection.state.value
            if (transport !is AdbConnectionState.Connected || transport.generation != held.generation) {
                return Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
            }
            if (control.get().lease != held) {
                return Result.Failure(DeviceError("cancelled", "Device control was stopped."))
            }
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                operation.cancelAndJoin()
                synchronized(runtimeLock) {
                    if (activeOperation === operation) activeOperation = null
                }
                actionLock.unlock()
            }
        }
    }

    suspend fun scheduledIntent(spec: IntentLaunchSpec): Result<DeviceResult, DeviceError> {
        val owner = register(DisplayPolicy.VirtualOnly)
        return try {
            executeStep(owner, ControlStep.LaunchIntent(spec), ActionDisplay.Hidden, 45_000)
        } finally {
            withContext(NonCancellable) { unregister(owner) }
        }
    }

    suspend fun requireUnlocked(owner: String): Result<Unit, DeviceError> = credentials.requireUnlocked(owner)

    private fun invalidate(held: LeaseState.Held) {
        val updated = updateControl { current ->
            if (current.lease == held) current.copy(lease = LeaseState.Invalidated(held.leaseId, held.owner, held.generation)) else current
        }
        if (updated.lease !is LeaseState.Invalidated || updated.lease.leaseId != held.leaseId) return
        val op = synchronized(runtimeLock) { if (activeLeaseId == held.leaseId) activeOperation else null }
        op?.cancel()
        val cleanup = scope.launch {
            op?.join()
            inputLeases.revoke(held.owner)
            backend.forget(held.owner)
        }
        synchronized(runtimeLock) { activeCleanup = cleanup }
    }

    private suspend fun release(owner: String, transform: (RegisteredOwner) -> RegisteredOwner?) {
        var releasing: LeaseState.Releasing? = null
        val previous = updateControl { current ->
            releasing = null
            val nextOwner = current.owners[owner]?.let(transform)
            val nextOwners = if (nextOwner == null) current.owners - owner else current.owners + (owner to nextOwner)
            val lease = current.lease
            val nextLease = when (lease) {
                is LeaseState.Held -> if (lease.owner == owner) LeaseState.Releasing(lease.leaseId, lease.owner, lease.generation).also { releasing = it } else lease
                is LeaseState.Invalidated -> if (lease.owner == owner) LeaseState.Releasing(lease.leaseId, lease.owner, lease.generation).also { releasing = it } else lease
                is LeaseState.Releasing, null -> lease
            }
            current.copy(owners = nextOwners, lease = nextLease)
        }
        val target = releasing
        if (target != null) {
            val (op, prevCleanup) = synchronized(runtimeLock) {
                val matchedOp = if (activeLeaseId == target.leaseId) activeOperation else null
                matchedOp to activeCleanup
            }
            op?.cancel()
            val cleanup = scope.launch {
                try {
                    prevCleanup?.join()
                    op?.join()
                    hiddenApps.release(owner)
                    inputLeases.revoke(owner)
                    backend.forget(owner)
                } finally {
                    updateControl { if (it.lease == target) it.copy(lease = null) else it }
                }
            }
            synchronized(runtimeLock) { activeCleanup = cleanup }
            cleanup.join()
        } else if (previous.lease is LeaseState.Releasing && previous.lease.owner == owner) {
            synchronized(runtimeLock) { activeCleanup }?.join()
        }
    }

    private fun acquire(owner: String): Result<Pair<LeaseState.Held, DisplayPolicy>, DeviceError> {
        val transport = connection.state.value
        val setupSnapshot = setup.state.value
        val newId = leaseSequence.incrementAndGet()
        var failure: DeviceError? = null
        var acquired: Pair<LeaseState.Held, DisplayPolicy>? = null
        val cleanupDone = synchronized(runtimeLock) { activeCleanup?.isCompleted != false }
        updateControl { current ->
            failure = null
            acquired = null
            val registered = current.owners[owner]
            if (registered == null) { failure = invalidOwner().error; return@updateControl current }
            if (registered.status == OwnerState.Stopped) {
                failure = DeviceError("cancelled", "Device control was stopped. Send a new message to resume it.")
                return@updateControl current
            }
            if (transport !is AdbConnectionState.Connected) {
                if (!requiresSetup(transport, setupSnapshot)) {
                    failure = DeviceError("adb_disconnected", "Android debugging is reconnecting.")
                    return@updateControl current
                }
                failure = DeviceError("disconnected", "Connect Android debugging in Settings to use device control.")
                return@updateControl current.copy(owners = current.owners + (owner to registered.copy(status = OwnerState.NeedsAccess(transport.generation))))
            }
            val policy = registered.context.policy
            when (val lease = current.lease) {
                is LeaseState.Releasing -> { failure = busy().error; current }
                is LeaseState.Held -> {
                    if (lease.generation != transport.generation) {
                        val held = LeaseState.Held(newId, owner, transport.generation)
                        acquired = held to policy
                        current.copy(lease = held)
                    } else if (lease.owner == owner) {
                        acquired = lease to policy
                        current
                    } else { failure = busy().error; current }
                }
                is LeaseState.Invalidated -> {
                    if (lease.owner != owner || !cleanupDone) { failure = busy().error; current }
                    else {
                        val held = LeaseState.Held(newId, owner, transport.generation)
                        acquired = held to policy
                        current.copy(lease = held)
                    }
                }
                null -> {
                    val held = LeaseState.Held(newId, owner, transport.generation)
                    acquired = held to policy
                    current.copy(lease = held)
                }
            }
        }
        return acquired?.let { Result.Success(it) } ?: Result.Failure(failure ?: busy().error)
    }

    private suspend fun dispatch(lease: LeaseState.Held, policy: DisplayPolicy, step: ControlStep, requestedDisplay: ActionDisplay): Result<DeviceResult, DeviceError> {
        checkLease(lease)
        val display = if (step is ControlStep.LaunchIntent) {
            if (policy == DisplayPolicy.VirtualOnly) ActionDisplay.Hidden else requestedDisplay
        } else {
            hiddenApps.resolveDisplay(lease.owner, policy).getOrElse { return Result.Failure(it) }
        }
        if (display == ActionDisplay.Physical) requireUnlocked(lease.owner).handleFailure { return Result.Failure(it) }
        checkLease(lease)
        val result: Result<DeviceResult, DeviceError> = when (step) {
            is ControlStep.LaunchIntent -> backend.launchIntent(lease.owner, policy, display, step.spec).map(DeviceResult::Launched)
            ControlStep.Screenshot -> backend.screenshot(lease.owner, policy).map(DeviceResult::Captured)
            is ControlStep.Tap -> backend.tap(lease.owner, policy, step.x, step.y, step.screenshotId, step.durationMs).map { DeviceResult.Completed }
            is ControlStep.LongPress -> backend.longPress(lease.owner, policy, step.x, step.y, step.screenshotId, step.durationMs).map { DeviceResult.Completed }
            is ControlStep.Swipe -> backend.swipe(lease.owner, policy, step.x1, step.y1, step.x2, step.y2, step.screenshotId, step.durationMs).map { DeviceResult.Completed }
            is ControlStep.TypeText -> withInputLease(lease.owner) { grant -> backend.type(lease.owner, policy, grant, step.text) }.map { DeviceResult.Completed }
            ControlStep.EditorAction -> withInputLease(lease.owner) { grant -> backend.editorAction(lease.owner, policy, grant) }.map { DeviceResult.Completed }
            is ControlStep.Press -> backend.press(lease.owner, policy, step.action).map { DeviceResult.Completed }
            is ControlStep.Wait -> backend.waitForIdle(lease.owner, policy, step.quietMs).map { DeviceResult.WaitIdle }
        }
        checkLease(lease)
        return result
    }

    private suspend fun <T> withInputLease(owner: String, block: suspend (InputLeaseGrant) -> Result<T, DeviceError>): Result<T, DeviceError> {
        val lease = inputLeases.begin(owner)
        return try {
            block(InputLeaseGrant(lease.token, lease.expiresAt))
        } finally {
            inputLeases.revoke(owner, lease.token)
        }
    }

    private suspend fun checkLease(held: LeaseState.Held) {
        val transport = connection.state.value
        if (transport !is AdbConnectionState.Connected || transport.generation != held.generation) invalidate(held)
        if (control.get().lease != held) throw CancellationException("Device control lease ended.")
        currentCoroutineContext().ensureActive()
    }

    private fun invalidOwner() = Result.Failure(DeviceError("invalid_owner", "The conversation is no longer active."))

    private fun busy() = Result.Failure(DeviceError("busy", "Another conversation or command owns device control."))
}
