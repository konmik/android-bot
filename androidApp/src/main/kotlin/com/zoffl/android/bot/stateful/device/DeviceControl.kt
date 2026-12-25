package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.ActionDisplay
import com.zoffl.android.bot.gateway.device.AdbAuthorization
import com.zoffl.android.bot.gateway.device.BatchStep
import com.zoffl.android.bot.gateway.device.BatchStepResult
import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceAdbBackend
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.InputLeaseGrant
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.controlStepCommand
import com.zoffl.android.bot.gateway.device.requestedIntentDisplay
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import com.zoffl.android.bot.util.stateful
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
import kotlinx.coroutines.flow.first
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

    private class BatchRunState {
        @Volatile var result: Result<List<BatchStepResult>, DeviceError>? = null
        @Volatile var timedOut: Boolean = false
    }

    private fun readiness(transport: AdbConnectionState, setup: AdbSetupState, current: DeviceControlLeasesState): DeviceState {
        val connected = transport is AdbConnectionState.Connected
        val active = isLeaseActive(current.lease)
        if (connected || !requiresSetup(transport, setup)) return Readiness.Ready(DeviceControlState(active, connected))
        val required = accessRequiredOwners(current, transport.generation)
        return if (required.isEmpty()) Readiness.NotSetUp else Readiness.Partial(DeviceControlSetupState(active, required))
    }

    private fun isLeaseActive(lease: DeviceLeaseState?): Boolean =
        lease is DeviceLeaseState.Held || lease is DeviceLeaseState.Invalidated

    private fun accessRequiredOwners(current: DeviceControlLeasesState, generation: Long): Set<String> =
        current.owners.filterValues { needsAccessForGeneration(it, generation) }.keys

    private fun needsAccessForGeneration(owner: RegisteredDeviceOwner, generation: Long): Boolean =
        owner.status is DeviceOwnerState.NeedsAccess && owner.status.generation == generation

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
        return runBatchWithActionLock(held, policy, steps, timeoutMs)
    }

    private suspend fun runBatchWithActionLock(
        held: DeviceLeaseState.Held,
        policy: DisplayPolicy,
        steps: List<BatchStep>,
        timeoutMs: Long,
    ): Result<List<BatchStepResult>, DeviceError> {
        var operation: Job? = null
        return try {
            val runState = BatchRunState()
            val pending = launchBatchOperation(held, policy, steps, timeoutMs, runState)
            operation = pending
            executeRegisteredBatch(held, pending, runState)
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            timeoutError()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            batchCancellationFailure(held) ?: throw cancelled
        } finally {
            finishBatchOperation(operation)
        }
    }

    private suspend fun executeRegisteredBatch(
        held: DeviceLeaseState.Held,
        pending: Job,
        runState: BatchRunState,
    ): Result<List<BatchStepResult>, DeviceError> {
        if (!registerActiveOperation(held, pending)) return disconnectedError()
        return runPendingBatch(held, pending, runState)
    }

    private fun launchBatchOperation(
        held: DeviceLeaseState.Held,
        policy: DisplayPolicy,
        steps: List<BatchStep>,
        timeoutMs: Long,
        runState: BatchRunState,
    ): Job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            runState.result = withTimeout(timeoutMs.milliseconds) {
                checkLease(held)
                executeBatchSteps(held, policy, steps)
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            runState.timedOut = true
        }
    }

    private suspend fun executeBatchSteps(
        held: DeviceLeaseState.Held,
        policy: DisplayPolicy,
        steps: List<BatchStep>,
    ): Result<List<BatchStepResult>, DeviceError> {
        val results = ArrayList<BatchStepResult>(steps.size)
        for (item in steps) {
            val outcome = executeSingleBatchStep(held, policy, item).getOrElse { return Result.Failure(it) }
            results.add(BatchStepResult(controlStepCommand(item.step), outcome))
        }
        return Result.Success(results)
    }

    private suspend fun executeSingleBatchStep(
        held: DeviceLeaseState.Held,
        policy: DisplayPolicy,
        item: BatchStep,
    ): Result<DeviceResult, DeviceError> = withTimeout(item.timeoutMs.milliseconds) {
        val requestedDisplay = requestedIntentDisplay(item.hidden)
        dispatch(held, policy, item.step, requestedDisplay)
    }

    private fun registerActiveOperation(held: DeviceLeaseState.Held, pending: Job): Boolean = synchronized(runtimeLock) {
        if (leases.state.value.lease != held) return false
        leases.setActiveOperationLease(held.leaseId)
        activeOperation = pending
        true
    }

    private suspend fun runPendingBatch(
        held: DeviceLeaseState.Held,
        pending: Job,
        runState: BatchRunState,
    ): Result<List<BatchStepResult>, DeviceError> {
        currentCoroutineContext().ensureActive()
        pending.start()
        pending.join()
        currentCoroutineContext().ensureActive()
        if (runState.timedOut) return timeoutError()
        return runState.result ?: stoppedOrDisconnected(held)
    }

    private fun batchCancellationFailure(
        held: DeviceLeaseState.Held,
    ): Result<List<BatchStepResult>, DeviceError>? {
        if (isLeaseDisconnected(held)) return disconnectedError()
        return leaseEndedFailure(held)
    }

    private fun leaseEndedFailure(
        held: DeviceLeaseState.Held,
    ): Result<List<BatchStepResult>, DeviceError>? =
        if (leases.state.value.lease != held) cancelledError() else null

    private suspend fun finishBatchOperation(operation: Job?) {
        withContext(NonCancellable) {
            if (operation != null) operation.cancelAndJoin()
            synchronized(runtimeLock) {
                if (activeOperation === operation) activeOperation = null
            }
            actionLock.unlock()
        }
    }

    private fun isLeaseDisconnected(held: DeviceLeaseState.Held): Boolean {
        val transport = connection.state.value
        return transport !is AdbConnectionState.Connected || transport.generation != held.generation
    }

    private fun stoppedOrDisconnected(held: DeviceLeaseState.Held): Result<List<BatchStepResult>, DeviceError> =
        if (isLeaseDisconnected(held)) disconnectedError() else cancelledError()

    private fun disconnectedError() = Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))

    private fun timeoutError() = Result.Failure(DeviceError("timeout", "The device command timed out."))

    private fun cancelledError() = Result.Failure(DeviceError("cancelled", "Device control was stopped."))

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
        val (op, prevCleanup) = cancelActiveOperation(held.leaseId)
        val cleanup = scope.launch { runInvalidationCleanup(listOfNotNull(prevCleanup, op), held.owner) }
        synchronized(runtimeLock) { activeCleanup = cleanup }
    }

    private suspend fun runInvalidationCleanup(jobs: List<Job>, owner: String) {
        awaitJobs(jobs)
        inputSession.revokeLease(owner)
        backend.forget(owner)
    }

    private suspend fun awaitJobs(jobs: List<Job>) {
        for (job in jobs) job.join()
    }

    private fun cancelActiveOperation(leaseId: Long): Pair<Job?, Job?> {
        val pair = synchronized(runtimeLock) {
            val matchedOp = if (leases.state.value.activeOperationLeaseId == leaseId) activeOperation else null
            matchedOp to activeCleanup
        }
        pair.first?.cancel()
        return pair
    }

    private suspend fun release(owner: String, action: DeviceOwnerReleaseAction) {
        val (previousLease, target) = leases.beginRelease(owner, action)
        syncState()
        if (target != null) {
            runTargetRelease(owner, target)
        } else {
            awaitExistingRelease(previousLease, owner)
        }
    }

    private suspend fun runTargetRelease(owner: String, target: DeviceLeaseState.Releasing) {
        val (op, prevCleanup) = cancelActiveOperation(target.leaseId)
        val cleanup = scope.launch { executeReleaseCleanup(listOfNotNull(prevCleanup, op), owner, target) }
        synchronized(runtimeLock) { activeCleanup = cleanup }
        cleanup.join()
    }

    private suspend fun executeReleaseCleanup(jobs: List<Job>, owner: String, target: DeviceLeaseState.Releasing) {
        try {
            awaitJobs(jobs)
            releaseOwnerResources(owner)
        } finally {
            leases.finishRelease(target)
            syncState()
        }
    }

    private suspend fun releaseOwnerResources(owner: String) {
        hiddenApps.release(owner)
        inputSession.revokeLease(owner)
        backend.forget(owner)
    }

    private suspend fun awaitExistingRelease(previousLease: DeviceLeaseState?, owner: String) {
        if (isOwnerReleasing(previousLease, owner)) {
            leases.state.first { it.lease != previousLease }
        }
    }

    private fun isOwnerReleasing(lease: DeviceLeaseState?, owner: String): Boolean =
        if (lease is DeviceLeaseState.Releasing) lease.owner == owner else false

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
        val display = resolveAndUnlockDisplay(lease.owner, policy, step, requestedDisplay).getOrElse { return Result.Failure(it) }
        checkLease(lease)
        val result = executeControlStep(lease.owner, policy, display, step)
        checkLease(lease)
        return result
    }

    private suspend fun resolveAndUnlockDisplay(
        owner: String,
        policy: DisplayPolicy,
        step: ControlStep,
        requestedDisplay: ActionDisplay,
    ): Result<ActionDisplay, DeviceError> {
        val display = resolveStepDisplay(owner, policy, step, requestedDisplay).getOrElse { return Result.Failure(it) }
        if (display == ActionDisplay.Physical) {
            requireUnlocked(owner).handleFailure { return Result.Failure(it) }
        }
        return Result.Success(display)
    }

    private suspend fun resolveStepDisplay(
        owner: String,
        policy: DisplayPolicy,
        step: ControlStep,
        requestedDisplay: ActionDisplay,
    ): Result<ActionDisplay, DeviceError> {
        if (step !is ControlStep.LaunchIntent) return hiddenApps.resolveDisplay(owner, policy)
        val display = if (policy == DisplayPolicy.VirtualOnly) ActionDisplay.Hidden else requestedDisplay
        return Result.Success(display)
    }

    private suspend fun executeControlStep(
        owner: String,
        policy: DisplayPolicy,
        display: ActionDisplay,
        step: ControlStep,
    ): Result<DeviceResult, DeviceError> = when (step) {
        is ControlStep.LaunchIntent -> launchIntentStep(owner, policy, display, step)
        ControlStep.Screenshot -> screenshotStep(owner, policy)
        is ControlStep.Wait -> waitStep(owner, policy, step)
        else -> completedStep(owner, policy, step)
    }

    private suspend fun launchIntentStep(
        owner: String,
        policy: DisplayPolicy,
        display: ActionDisplay,
        step: ControlStep.LaunchIntent,
    ): Result<DeviceResult, DeviceError> = backend.launchIntent(owner, policy, display, step.spec).map(DeviceResult::Launched)

    private suspend fun screenshotStep(
        owner: String,
        policy: DisplayPolicy,
    ): Result<DeviceResult, DeviceError> = backend.screenshot(owner, policy).map(DeviceResult::Captured)

    private suspend fun waitStep(
        owner: String,
        policy: DisplayPolicy,
        step: ControlStep.Wait,
    ): Result<DeviceResult, DeviceError> = backend.waitForIdle(owner, policy, step.quietMs).map { DeviceResult.WaitIdle }

    private suspend fun completedStep(
        owner: String,
        policy: DisplayPolicy,
        step: ControlStep,
    ): Result<DeviceResult, DeviceError> = runCompletedStep(owner, policy, step).map { DeviceResult.Completed }

    private suspend fun runCompletedStep(
        owner: String,
        policy: DisplayPolicy,
        step: ControlStep,
    ): Result<Unit, DeviceError> = when (step) {
        is ControlStep.Tap -> backend.tap(owner, policy, step.x, step.y, step.screenshotId, step.durationMs)
        is ControlStep.LongPress -> backend.longPress(owner, policy, step.x, step.y, step.screenshotId, step.durationMs)
        is ControlStep.Swipe -> backend.swipe(owner, policy, step.x1, step.y1, step.x2, step.y2, step.screenshotId, step.durationMs)
        else -> runInputOrPressStep(owner, policy, step)
    }

    private suspend fun runInputOrPressStep(
        owner: String,
        policy: DisplayPolicy,
        step: ControlStep,
    ): Result<Unit, DeviceError> = when (step) {
        is ControlStep.TypeText -> withInputLease(owner) { grant -> backend.type(owner, policy, grant, step.text) }
        ControlStep.EditorAction -> withInputLease(owner) { grant -> backend.editorAction(owner, policy, grant) }
        is ControlStep.Press -> backend.press(owner, policy, step.action)
        else -> Result.Success(Unit)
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
