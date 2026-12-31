package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.ActionDisplay
import com.zoffl.android.bot.gateway.device.AdbAuthorization
import com.zoffl.android.bot.gateway.device.BatchStep
import com.zoffl.android.bot.gateway.device.BatchStepResult
import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceActions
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
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import com.zoffl.android.bot.util.stateful
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val execution = DeviceControlExecution(
        connection = connection,
        setup = setup,
        hiddenApps = hiddenApps,
        backend = backend,
        inputSession = inputSession,
        credentials = credentials,
        leases = leases,
    )

    private val stateful: Stateful<DeviceState> = stateful(
        scope = scope,
        initial = deviceReadiness(connection.state.value, setup.state.value, leases.state.value),
        reduce = { [transport, setupState, leaseState] -> deviceReadiness(transport, setupState, leaseState) },
        combined = combine(connection.state, setup.state, leases.state, ::Triple),
    )
    val state: StateFlow<DeviceState> = stateful.state

    init {
        scope.launch(dispatchers.io, start = CoroutineStart.UNDISPATCHED) {
            combine(connection.state, leases.state, ::Pair).collect { [transport, leaseState] ->
                val held = leaseState.lease as? DeviceLeaseState.Held ?: return@collect
                if (isTransportStaleForLease(transport, held)) {
                    leases.invalidate(held)
                }
            }
        }
        scope.launch(dispatchers.io, start = CoroutineStart.UNDISPATCHED) {
            reconcileInvalidationsLoop()
        }
    }

    fun register(policy: DisplayPolicy, cwd: String? = null): String {
        val owner = UUID.randomUUID().toString()
        leases.register(owner, policy, cwd)
        return owner
    }

    fun ownerContext(owner: String): Result<DeviceOwnerContext, DeviceError> =
        leases.ownerContext(owner)

    fun resume(owner: String, policy: DisplayPolicy? = null) {
        leases.resume(owner, policy)
    }

    suspend fun finish(owner: String) {
        completeRelease(owner, leases.beginFinish(owner))
    }

    suspend fun unregister(owner: String) {
        completeRelease(owner, leases.beginUnregister(owner))
    }

    suspend fun stop() {
        val [owner, transition] = leases.beginStopActive() ?: return
        completeRelease(owner, transition)
    }

    fun ownerStatus(owner: String): Result<DeviceOwnerStatus, DeviceError> =
        leases.ownerStatus(owner, connection.state.value is AdbConnectionState.Connected)

    suspend fun executeStep(owner: String, step: ControlStep, display: ActionDisplay, timeoutMs: Long): Result<DeviceResult, DeviceError> =
        execution.executeStep(owner, step, display, timeoutMs)

    suspend fun executeBatch(owner: String, steps: List<BatchStep>, timeoutMs: Long): Result<List<BatchStepResult>, DeviceError> =
        execution.executeBatch(owner, steps, timeoutMs)

    suspend fun launchScheduledIntent(spec: IntentLaunchSpec): Result<DeviceResult, DeviceError> {
        val owner = register(DisplayPolicy.VirtualOnly)
        return try {
            executeStep(owner, ControlStep.LaunchIntent(spec), ActionDisplay.Hidden, 45_000)
        } finally {
            withContext(NonCancellable) {
                withTimeoutOrNull(10.seconds) {
                    captureResult("Could not unregister scheduled intent owner.") { unregister(owner) }
                        .handleFailure { }
                }
            }
        }
    }

    private suspend fun reconcileInvalidationsLoop() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val invalidated = leases.awaitPendingInvalidation()
            reconcileInvalidation(invalidated)
        }
    }

    private suspend fun reconcileInvalidation(invalidated: DeviceLeaseState.Invalidated) {
        try {
            leases.awaitExecutionEnd(invalidated.leaseId)
            if (leases.isPendingInvalidation(invalidated.leaseId)) {
                revokeInputAndForgetBackend(invalidated.owner)
            }
        } finally {
            withContext(NonCancellable) {
                leases.finishInvalidation(invalidated.leaseId)
            }
        }
    }

    private fun revokeInputAndForgetBackend(owner: String) {
        captureResult("Could not revoke input lease for $owner.") { inputSession.revokeLease(owner) }
            .handleFailure { }
        captureResult("Could not forget device backend state for $owner.") { backend.forget(owner) }
            .handleFailure { }
    }

    private suspend fun completeRelease(owner: String, transition: ReleaseTransition) {
        val target = transition.started
        if (target != null) runTargetRelease(owner, target)
        else transition.existing?.let { leases.awaitReleaseComplete(it.leaseId) }
    }

    private suspend fun runTargetRelease(owner: String, target: DeviceLeaseState.Releasing) {
        try {
            leases.awaitExecutionEnd(target.leaseId)
            releaseOwnerResources(owner)
        } finally {
            withContext(NonCancellable) {
                leases.finishRelease(target)
            }
        }
    }

    private suspend fun releaseOwnerResources(owner: String) {
        captureResult("Could not release hidden app for $owner.") { hiddenApps.release(owner) }
            .flatMap { it }
            .handleFailure { }
        revokeInputAndForgetBackend(owner)
    }
}

private class DeviceControlExecution(
    private val connection: AdbConnection,
    private val setup: AndroidAdbSetup,
    private val hiddenApps: HiddenApps,
    private val backend: DeviceAdbBackend,
    private val inputSession: AdbInputSession,
    private val credentials: ScreenCredentials,
    private val leases: DeviceControlLeases,
) {
    suspend fun executeStep(owner: String, step: ControlStep, display: ActionDisplay, timeoutMs: Long): Result<DeviceResult, DeviceError> =
        executeBatch(owner, listOf(BatchStep(step, display == ActionDisplay.Hidden, timeoutMs)), timeoutMs).map { it.single().result }

    suspend fun executeBatch(owner: String, steps: List<BatchStep>, timeoutMs: Long): Result<List<BatchStepResult>, DeviceError> {
        currentCoroutineContext().ensureActive()
        val [held, policy] = acquireExecution(owner).getOrElse { return Result.Failure(it) }
        return try {
            validateBatchSteps(policy, steps).handleFailure { return Result.Failure(it) }
            runBatchStepsCancellable(held, policy, steps, timeoutMs)
        } finally {
            withContext(NonCancellable) {
                leases.endExecution(held.leaseId)
            }
        }
    }

    private fun validateBatchSteps(policy: DisplayPolicy, steps: List<BatchStep>): Result<Unit, DeviceError> {
        for ([step, hidden] in steps) {
            validateControlPolicy(policy, step, hidden).handleFailure { return Result.Failure(it) }
        }
        return Result.Success(Unit)
    }

    private fun validateControlPolicy(policy: DisplayPolicy, step: ControlStep, hidden: Boolean?): Result<Unit, DeviceError> = when {
        policy == DisplayPolicy.VirtualOnly && hidden == false ->
            Result.Failure(DeviceError("policy_denied", "This conversation can only control an app on a virtual display."))
        step is ControlStep.Press -> DeviceActions.validatePress(policy, step.action)
        else -> Result.Success(Unit)
    }

    private fun acquireExecution(owner: String): Result<Pair<DeviceLeaseState.Held, DisplayPolicy>, DeviceError> {
        val transport = connection.state.value
        val setupSnapshot = setup.state.value
        val result = leases.beginExecution(owner, transport, requiresDeviceSetup(transport, setupSnapshot))
        return verifyOrInvalidateAcquiredLease(result)
    }

    private fun verifyOrInvalidateAcquiredLease(
        result: Result<Pair<DeviceLeaseState.Held, DisplayPolicy>, DeviceError>,
    ): Result<Pair<DeviceLeaseState.Held, DisplayPolicy>, DeviceError> {
        val pair = result.getOrElse { return Result.Failure(it) }
        if (!isLeaseStale(pair.first)) return Result.Success(pair)
        leases.endExecution(pair.first.leaseId)
        leases.invalidate(pair.first)
        return disconnectedError()
    }

    private suspend fun runBatchStepsCancellable(
        held: DeviceLeaseState.Held,
        policy: DisplayPolicy,
        steps: List<BatchStep>,
        timeoutMs: Long,
    ): Result<List<BatchStepResult>, DeviceError> {
        var outcome: Result<List<BatchStepResult>, DeviceError>? = null
        coroutineScope {
            val workJob = launch(start = CoroutineStart.UNDISPATCHED) {
                val timed = withTimeoutOrNull(timeoutMs.milliseconds) {
                    executeBatchSteps(held, policy, steps)
                }
                if (timed == null) currentCoroutineContext().ensureActive()
                outcome = timed ?: timeoutError()
            }
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                leases.state.first { !isLeaseHeld(it, held.leaseId) }
                workJob.cancel()
            }
            workJob.join()
            watcher.cancel()
        }
        currentCoroutineContext().ensureActive()
        val result = outcome ?: return stoppedOrDisconnected(held)
        return if (leases.isHeld(held.leaseId)) result else stoppedOrDisconnected(held)
    }

    private suspend fun executeBatchSteps(
        held: DeviceLeaseState.Held,
        policy: DisplayPolicy,
        steps: List<BatchStep>,
    ): Result<List<BatchStepResult>, DeviceError> {
        verifyLeaseOrInvalidate(held).handleFailure { return Result.Failure(it) }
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
    ): Result<DeviceResult, DeviceError> {
        val result = withTimeoutOrNull(item.timeoutMs.milliseconds) {
            val requestedDisplay = requestedIntentDisplay(item.hidden)
            executeLeaseCheckedStep(held, policy, item.step, requestedDisplay)
        }
        if (result != null) return result
        currentCoroutineContext().ensureActive()
        return timeoutError()
    }

    private suspend fun executeLeaseCheckedStep(
        lease: DeviceLeaseState.Held,
        policy: DisplayPolicy,
        step: ControlStep,
        requestedDisplay: ActionDisplay,
    ): Result<DeviceResult, DeviceError> {
        verifyLeaseOrInvalidate(lease).handleFailure { return Result.Failure(it) }
        val display = resolveAndUnlockDisplay(lease.owner, policy, step, requestedDisplay)
            .getOrElse { return Result.Failure(it) }
        verifyLeaseOrInvalidate(lease).handleFailure { return Result.Failure(it) }
        val result = executeControlStep(lease.owner, policy, display, step)
        verifyLeaseOrInvalidate(lease).handleFailure { return Result.Failure(it) }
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
            credentials.requireUnlocked(owner).handleFailure { return Result.Failure(it) }
        }
        return Result.Success(display)
    }

    private fun resolveStepDisplay(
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
        is ControlStep.LaunchIntent -> backend.launchIntent(owner, policy, display, step.spec).map(DeviceResult::Launched)
        ControlStep.Screenshot -> backend.screenshot(owner, policy).map(DeviceResult::Captured)
        is ControlStep.Wait -> backend.waitForIdle(owner, policy, step.quietMs).map { DeviceResult.WaitIdle }
        else -> executeUnitStep(owner, policy, step).map { DeviceResult.Completed }
    }

    private suspend fun executeUnitStep(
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

    private suspend fun verifyLeaseOrInvalidate(held: DeviceLeaseState.Held): Result<Unit, DeviceError> {
        currentCoroutineContext().ensureActive()
        if (isLeaseStale(held)) {
            leases.invalidate(held)
            return disconnectedError()
        }
        return if (leases.isHeld(held.leaseId)) Result.Success(Unit) else cancelledError()
    }

    private fun isLeaseStale(held: DeviceLeaseState.Held): Boolean =
        isTransportStaleForLease(connection.state.value, held)

    private fun stoppedOrDisconnected(held: DeviceLeaseState.Held): Result<List<BatchStepResult>, DeviceError> =
        if (isLeaseStale(held)) disconnectedError() else cancelledError()

    private fun disconnectedError() = Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))

    private fun timeoutError() = Result.Failure(DeviceError("timeout", "The device command timed out."))

    private fun cancelledError() = Result.Failure(DeviceError("cancelled", "Device control was stopped."))
}

private fun deviceReadiness(transport: AdbConnectionState, setup: AdbSetupState, current: DeviceControlLeasesState): DeviceState {
    val connected = transport is AdbConnectionState.Connected
    val active = isLeaseActive(current.lease)
    if (connected or !requiresDeviceSetup(transport, setup)) return Readiness.Ready(DeviceControlState(active, connected))
    val required = accessRequiredOwners(current, transport.generation)
    return if (required.isEmpty()) Readiness.NotSetUp else Readiness.Partial(DeviceControlSetupState(active, required))
}

private fun isLeaseActive(lease: DeviceLeaseState?): Boolean =
    (lease is DeviceLeaseState.Held) or (lease is DeviceLeaseState.Invalidated)

private fun accessRequiredOwners(current: DeviceControlLeasesState, generation: Long): Set<String> =
    current.owners.filterValues { it.status == DeviceOwnerState.NeedsAccess(generation) }.keys

private fun requiresDeviceSetup(transport: AdbConnectionState, setup: AdbSetupState): Boolean = when (transport.authorization) {
    AdbAuthorization.Unknown -> !setup.enabled
    AdbAuthorization.Accepted -> false
    AdbAuthorization.PairingRequired -> true
}

private fun isTransportStaleForLease(transport: AdbConnectionState, held: DeviceLeaseState.Held): Boolean =
    transport !is AdbConnectionState.Connected || transport.generation != held.generation
