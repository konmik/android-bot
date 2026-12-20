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
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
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
    private val inputSession: AdbInputSession,
    private val credentials: ScreenCredentials,
    private val leases: DeviceControlLeases,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val runtimeLock = Any()
    private val actionLock = Mutex()
    private var activeOperation: Job? = null
    private var activeCleanup: Job? = null

    private val stateful: Stateful<DeviceState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = readiness(connection.state.value, setup.state.value, leases.state.value),
        reduce = { (transport, setupState, leaseState) -> readiness(transport, setupState, leaseState) },
        combined = combine(connection.state, setup.state, leases.state, ::Triple),
    )
    val state: StateFlow<DeviceState> = stateful.state

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.state.collect { transport ->
                val held = leases.state.value.lease as? DeviceLeaseState.Held ?: return@collect
                if (transport !is AdbConnectionState.Connected || held.generation != transport.generation) {
                    invalidate(held)
                }
            }
        }
    }

    private fun syncState() {
        val transport = connection.state.value
        val setupState = setup.state.value
        val leaseState = leases.state.value
        stateful.update { readiness(transport, setupState, leaseState) }
    }

    private fun readiness(transport: AdbConnectionState, setup: AdbSetupState, current: DeviceControlLeasesState): DeviceState {
        val connected = transport is AdbConnectionState.Connected
        val active = current.lease is DeviceLeaseState.Held || current.lease is DeviceLeaseState.Invalidated
        if (connected || !requiresSetup(transport, setup)) return Readiness.Ready(DeviceControlState(active, connected))
        val required = current.owners.filterValues { it.status is DeviceOwnerState.NeedsAccess && it.status.generation == transport.generation }.keys
        return if (required.isEmpty()) Readiness.NotSetUp else Readiness.Partial(DeviceControlSetupState(active, required))
    }

    private fun requiresSetup(transport: AdbConnectionState, setup: AdbSetupState): Boolean = when (transport.authorization) {
        AdbAuthorization.Unknown -> !setup.enabled
        AdbAuthorization.Accepted -> false
        AdbAuthorization.PairingRequired -> true
    }

    fun register(policy: DisplayPolicy, cwd: String? = null): String {
        val owner = UUID.randomUUID().toString()
        leases.register(owner, policy, cwd)
        syncState()
        return owner
    }

    fun ownerContext(owner: String): Result<DeviceOwnerContext, DeviceError> = leases.ownerContext(owner)

    fun displayPolicy(owner: String): Result<DisplayPolicy, DeviceError> = ownerContext(owner).map { it.policy }

    fun resume(owner: String, policy: DisplayPolicy? = null) {
        leases.resume(owner, policy)
        syncState()
    }

    suspend fun finish(owner: String) {
        release(owner, DeviceOwnerReleaseAction.ClearAccessRequired)
    }

    suspend fun unregister(owner: String) {
        release(owner, DeviceOwnerReleaseAction.Remove)
    }

    fun stop() {
        val owner = leases.activeLeaseOwner() ?: return
        scope.launch { release(owner, DeviceOwnerReleaseAction.Stop) }
    }

    fun ownerStatus(owner: String): Result<DeviceOwnerStatus, DeviceError> =
        leases.ownerStatus(owner, connection.state.value is AdbConnectionState.Connected)

    suspend fun executeStep(owner: String, step: ControlStep, display: ActionDisplay, timeoutMs: Long): Result<DeviceResult, DeviceError> =
        executeBatch(owner, listOf(BatchStep(step, display == ActionDisplay.Hidden, timeoutMs)), timeoutMs).map { it.single().result }

    suspend fun executeBatch(owner: String, steps: List<BatchStep>, timeoutMs: Long): Result<List<BatchStepResult>, DeviceError> {
        currentCoroutineContext().ensureActive()
        val (held, policy) = acquire(owner).getOrElse { return Result.Failure(it) }
        if (!actionLock.tryLock()) return busy()
        var operation: Job? = null
        var batchResult: Result<List<BatchStepResult>, DeviceError>? = null
        var timedOut = false
        try {
            val pending = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    batchResult = withTimeout(timeoutMs.milliseconds) {
                        checkLease(held)
                        steps.map { item ->
                            val outcome = withTimeout(item.timeoutMs.milliseconds) {
                                val requestedDisplay = if (item.hidden == false) ActionDisplay.Physical else ActionDisplay.Hidden
                                dispatch(held, policy, item.step, requestedDisplay)
                            }.getOrElse { return@withTimeout Result.Failure(it) }
                            BatchStepResult(controlStepCommand(item.step), outcome)
                        }.let { Result.Success(it) }
                    }
                } catch (_: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    timedOut = true
                }
            }
            operation = pending
            synchronized(runtimeLock) {
                if (leases.state.value.lease != held) {
                    return Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
                }
                leases.setActiveOperationLease(held.leaseId)
                activeOperation = pending
            }
            currentCoroutineContext().ensureActive()
            pending.start()
            pending.join()
            currentCoroutineContext().ensureActive()
            if (timedOut) return Result.Failure(DeviceError("timeout", "The device command timed out."))
            batchResult?.let { return it }
            val transport = connection.state.value
            if (transport !is AdbConnectionState.Connected || transport.generation != held.generation) {
                return Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
            }
            return Result.Failure(DeviceError("cancelled", "Device control was stopped."))
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            return Result.Failure(DeviceError("timeout", "The device command timed out."))
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            val transport = connection.state.value
            if (transport !is AdbConnectionState.Connected || transport.generation != held.generation) {
                return Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
            }
            if (leases.state.value.lease != held) {
                return Result.Failure(DeviceError("cancelled", "Device control was stopped."))
            }
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                operation?.cancelAndJoin()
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

    private fun invalidate(held: DeviceLeaseState.Held) {
        if (!leases.invalidate(held)) return
        syncState()
        val (op, prevCleanup) = synchronized(runtimeLock) {
            val matchedOp = if (leases.state.value.activeOperationLeaseId == held.leaseId) activeOperation else null
            matchedOp to activeCleanup
        }
        op?.cancel()
        val cleanup = scope.launch {
            prevCleanup?.join()
            op?.join()
            inputSession.revokeLease(held.owner)
            backend.forget(held.owner)
        }
        synchronized(runtimeLock) { activeCleanup = cleanup }
    }

    private suspend fun release(owner: String, action: DeviceOwnerReleaseAction) {
        val (previousLease, target) = leases.beginRelease(owner, action)
        syncState()
        if (target != null) {
            val (op, prevCleanup) = synchronized(runtimeLock) {
                val matchedOp = if (leases.state.value.activeOperationLeaseId == target.leaseId) activeOperation else null
                matchedOp to activeCleanup
            }
            op?.cancel()
            val cleanup = scope.launch {
                try {
                    prevCleanup?.join()
                    op?.join()
                    hiddenApps.release(owner)
                    inputSession.revokeLease(owner)
                    backend.forget(owner)
                } finally {
                    leases.finishRelease(target)
                    syncState()
                }
            }
            synchronized(runtimeLock) { activeCleanup = cleanup }
            cleanup.join()
        } else if (previousLease is DeviceLeaseState.Releasing && previousLease.owner == owner) {
            synchronized(runtimeLock) { activeCleanup }?.join()
        }
    }

    private fun acquire(owner: String): Result<Pair<DeviceLeaseState.Held, DisplayPolicy>, DeviceError> {
        val transport = connection.state.value
        val setupSnapshot = setup.state.value
        val cleanupDone = synchronized(runtimeLock) { activeCleanup?.isCompleted != false }
        val result = leases.acquire(owner, transport, requiresSetup(transport, setupSnapshot), cleanupDone)
        syncState()
        return result
    }

    private suspend fun dispatch(lease: DeviceLeaseState.Held, policy: DisplayPolicy, step: ControlStep, requestedDisplay: ActionDisplay): Result<DeviceResult, DeviceError> {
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
        val lease = inputSession.beginLease(owner)
        return try {
            block(InputLeaseGrant(lease.token, lease.expiresAt))
        } finally {
            inputSession.revokeLease(owner, lease.token)
        }
    }

    private suspend fun checkLease(held: DeviceLeaseState.Held) {
        val transport = connection.state.value
        if (transport !is AdbConnectionState.Connected || transport.generation != held.generation) invalidate(held)
        if (leases.state.value.lease != held) throw CancellationException("Device control lease ended.")
        currentCoroutineContext().ensureActive()
    }

    private fun busy() = Result.Failure(DeviceError("busy", "Another conversation or command owns device control."))
}
