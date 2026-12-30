package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class ActionDisplay { Physical, Hidden }

fun requestedIntentDisplay(hidden: Boolean?): ActionDisplay = if (hidden == false) ActionDisplay.Physical else ActionDisplay.Hidden

data class LaunchResult(val hidden: Boolean, val displayId: Int? = null, val taskId: Int? = null)

class HiddenApps(private val transport: AdbTransport, dispatchers: AppDispatchers) {
    private class OwnerLockEntry(val mutex: Mutex = Mutex(), var activeCount: Int = 0)

    private val scope = CoroutineScope(Job() + dispatchers.io)
    private val launchLock = Mutex()
    private val bindLock = Mutex()
    private val stateLock = Any()
    private val owners = HashMap<String, HiddenAppOwnerState>()
    private val ownerLocks = HashMap<String, OwnerLockEntry>()
    private var nextClearVersion = 0L
    private var connectionEpoch = 0L

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.statusEvents.collect { status ->
                if (status is AdbTransportStatus.Disconnected) invalidateAllOnDisconnect()
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.takeoverEvents.collect { event ->
                recordTakeover(event.owner, event.targetGeneration)
            }
        }
    }

    suspend fun launch(owner: String, policy: DisplayPolicy, spec: IntentLaunchSpec): Result<LaunchResult, DeviceError> =
        withOwnerLock(owner) {
            launchLock.withLock {
                executeHiddenLaunch(owner, policy, spec)
            }
        }

    suspend fun launchVisible(owner: String, policy: DisplayPolicy, spec: IntentLaunchSpec): Result<LaunchResult, DeviceError> =
        withOwnerLock(owner) {
            launchLock.withLock {
                executeVisibleLaunch(owner, policy, spec)
            }
        }

    fun checkAvailable(owner: String, policy: DisplayPolicy): Result<Unit, DeviceError> = resolveDisplay(owner, policy).map {}

    fun resolveDisplay(owner: String, policy: DisplayPolicy): Result<ActionDisplay, DeviceError> =
        resolveDisplayAndGeneration(owner, policy).map { it.first }

    fun clear(owner: String) {
        synchronized(stateLock) {
            val current = owners[owner] ?: HiddenAppOwnerState()
            owners[owner] = HiddenAppOwnerState(
                boundPolicy = current.boundPolicy,
                clearVersion = ++nextClearVersion,
                ownerEpoch = current.ownerEpoch + 1L,
            )
        }
    }

    suspend fun release(owner: String): Result<Unit, String> {
        if (transport.requireConnected() is Result.Failure) {
            removeOwnerLocked(owner)
            return Result.Success(Unit)
        }
        val version = resetOwnerForRelease(owner)
        return withContext(NonCancellable) {
            withTimeoutOrNull(3.seconds) {
                withOwnerLock(owner) {
                    launchLock.withLock {
                        clearReleasedRemoteTarget(owner, version)
                    }
                }
            } ?: Result.Failure("Timed out releasing hidden app.")
        }
    }

    suspend fun displayGeometry(owner: String, policy: DisplayPolicy): Result<HiddenDisplayGeometry, DeviceError> =
        runGuardedAction(owner, policy) { gen -> transport.displayGeometry(owner, gen) }

    suspend fun capture(owner: String, policy: DisplayPolicy): Result<HiddenCaptureResult, DeviceError> =
        runGuardedAction(owner, policy) { gen -> transport.capture(owner, gen) }

    suspend fun swipe(
        owner: String, policy: DisplayPolicy, operation: String,
        x: Float, y: Float, x2: Float, y2: Float, durationMs: Int, geometry: HiddenDisplayGeometry,
    ): Result<Unit, DeviceError> = runGuardedAction(owner, policy) { gen ->
        transport.swipe(owner, operation, x, y, x2, y2, durationMs, geometry, gen)
    }

    suspend fun press(owner: String, policy: DisplayPolicy, action: String): Result<Unit, DeviceError> =
        runGuardedAction(owner, policy, checkAfter = action != "back") { gen -> transport.press(owner, action, gen) }

    suspend fun typeText(owner: String, policy: DisplayPolicy, leaseToken: String, leaseDeadline: Long, value: String): Result<Unit, DeviceError> =
        runGuardedAction(owner, policy) { gen -> transport.typeText(owner, leaseToken, leaseDeadline, value, gen) }

    suspend fun editorAction(owner: String, policy: DisplayPolicy, leaseToken: String, leaseDeadline: Long): Result<Unit, DeviceError> =
        runGuardedAction(owner, policy) { gen -> transport.editorAction(owner, leaseToken, leaseDeadline, gen) }

    suspend fun lookup(owner: String, policy: DisplayPolicy, query: String): Result<List<InstalledApp>, DeviceError> =
        withOwnerLock(owner) {
            transport.requireConnected().handleFailure { return@withOwnerLock Result.Failure(it) }
            ensureBound(owner, policy).handleFailure { return@withOwnerLock Result.Failure(it) }
            invalidateBindingOnDisconnect(owner, transport.apps(owner, query))
        }

    suspend fun unlockScreen(owner: String, policy: DisplayPolicy, kind: CredentialKind, secret: String): Result<Unit, DeviceError> =
        withOwnerLock(owner) {
            ensureBound(owner, policy).handleFailure { return@withOwnerLock Result.Failure(it) }
            invalidateBindingOnDisconnect(owner, transport.unlockScreen(owner, kind, secret))
        }

    private suspend fun <T> withOwnerLock(owner: String, block: suspend () -> T): T {
        val entry = synchronized(stateLock) {
            ownerLocks.getOrPut(owner) { OwnerLockEntry() }.also { it.activeCount += 1 }
        }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(stateLock) {
                entry.activeCount -= 1
                if (entry.activeCount == 0 && owner !in owners) {
                    ownerLocks.remove(owner, entry)
                }
            }
        }
    }

    private suspend fun executeHiddenLaunch(
        owner: String,
        policy: DisplayPolicy,
        spec: IntentLaunchSpec,
    ): Result<LaunchResult, DeviceError> {
        val pending = HiddenAppTarget.Unavailable("hidden_launch_failed", "Hidden app launch did not finish.")
        val [previous, epochs] = beginPendingLaunch(owner, pending)
        val [launchEpoch, launchConnEpoch] = epochs
        var launchAttempted = false
        var failure: DeviceError? = null
        return try {
            prepareHiddenLaunch(owner, policy).handleFailure { failure = it; return Result.Failure(it) }
            launchAttempted = true
            val launched = invalidateBindingOnDisconnect(owner, transport.launchHidden(owner, spec))
                .getOrElse { failure = it; return Result.Failure(it) }
            val outcome = acceptLaunchedTarget(owner, launchEpoch, launchConnEpoch, launched)
            outcome.handleFailure { failure = it }
            outcome
        } finally {
            cleanupUnfinishedLaunch(owner, pending, previous, launchEpoch, failure, launchAttempted)
        }
    }

    private suspend fun prepareHiddenLaunch(owner: String, policy: DisplayPolicy): Result<Unit, DeviceError> {
        transport.requireConnected().handleFailure { return Result.Failure(it) }
        flushClears().handleFailure { return Result.Failure(it) }
        return ensureBound(owner, policy)
    }

    private suspend fun executeVisibleLaunch(
        owner: String,
        policy: DisplayPolicy,
        spec: IntentLaunchSpec,
    ): Result<LaunchResult, DeviceError> {
        val [capturedEpoch, capturedClearVersion] = captureClearSnapshot(owner)
        transport.requireConnected().handleFailure { return Result.Failure(it) }
        ensureBound(owner, policy).handleFailure { return Result.Failure(it) }
        invalidateBindingOnDisconnect(owner, transport.launchVisible(owner, spec)).handleFailure { return Result.Failure(it) }
        completeVisibleLaunch(owner, capturedEpoch, capturedClearVersion)
        return Result.Success(LaunchResult(false))
    }

    private suspend fun <T> runGuardedAction(
        owner: String,
        policy: DisplayPolicy,
        checkAfter: Boolean = true,
        call: suspend (Long?) -> Result<T, DeviceError>,
    ): Result<T, DeviceError> = withOwnerLock(owner) {
        val targetGeneration = prepareGuardedTarget(owner, policy).getOrElse { return@withOwnerLock Result.Failure(it) }
        val result = invalidateBindingOnDisconnect(owner, call(targetGeneration)).getOrElse { return@withOwnerLock Result.Failure(it) }
        if (checkAfter) checkAvailable(owner, policy).handleFailure { return@withOwnerLock Result.Failure(it) }
        Result.Success(result)
    }

    private suspend fun prepareGuardedTarget(owner: String, policy: DisplayPolicy): Result<Long?, DeviceError> {
        resolveDisplayAndGeneration(owner, policy).handleFailure { return Result.Failure(it) }
        transport.requireConnected().handleFailure { return Result.Failure(it) }
        flushOwnerClear(owner).handleFailure { return Result.Failure(it) }
        ensureBound(owner, policy).handleFailure { return Result.Failure(it) }
        return resolveDisplayAndGeneration(owner, policy).map { it.second }
    }

    private fun <T> invalidateBindingOnDisconnect(owner: String, result: Result<T, DeviceError>): Result<T, DeviceError> {
        if (result is Result.Failure && result.error.code == "adb_disconnected") {
            invalidateBinding(owner)
        }
        return result
    }

    private fun invalidateBinding(owner: String) {
        synchronized(stateLock) {
            val current = owners[owner] ?: return
            if (current.boundPolicy != null) {
                owners[owner] = current.copy(boundPolicy = null)
            }
        }
    }

    private fun beginPendingLaunch(owner: String, pending: HiddenAppTarget): Pair<HiddenAppTarget?, Pair<Long, Long>> = synchronized(stateLock) {
        val current = owners[owner] ?: HiddenAppOwnerState()
        val previous = effectiveTarget(current)
        owners[owner] = current.copy(target = pending)
        previous to (current.ownerEpoch to connectionEpoch)
    }

    private fun acceptLaunchedTarget(
        owner: String,
        launchEpoch: Long,
        launchConnEpoch: Long,
        launched: HiddenDisplayLaunch,
    ): Result<LaunchResult, DeviceError> = synchronized(stateLock) {
        val current = owners[owner]
        if (current == null || current.ownerEpoch != launchEpoch) {
            owners[owner] = (current ?: HiddenAppOwnerState()).copy(clearVersion = ++nextClearVersion)
            return@synchronized Result.Failure(DeviceError("cancelled", "Hidden app launch was cancelled."))
        }
        val accepted = resolveLaunchedTarget(current, launchConnEpoch, launched.generation)
        owners[owner] = current.copy(target = accepted)
        launchOutcomeForTarget(accepted, launched)
    }

    private fun captureClearSnapshot(owner: String): Pair<Long, Long?> = synchronized(stateLock) {
        val current = owners[owner] ?: HiddenAppOwnerState()
        current.ownerEpoch to current.clearVersion
    }

    private fun completeVisibleLaunch(owner: String, capturedEpoch: Long, capturedClearVersion: Long?) {
        synchronized(stateLock) {
            val current = owners[owner] ?: return
            owners[owner] = nextVisibleLaunchOwnerState(current, capturedEpoch, capturedClearVersion)
        }
    }

    private fun removeOwnerLocked(owner: String) {
        synchronized(stateLock) {
            owners.remove(owner)
            pruneOwnerLockLocked(owner)
        }
    }

    private fun pruneOwnerLockLocked(owner: String) {
        val entry = ownerLocks[owner]
        if (entry != null && entry.activeCount == 0) {
            ownerLocks.remove(owner, entry)
        }
    }

    private fun resetOwnerForRelease(owner: String): Long {
        clear(owner)
        return synchronized(stateLock) {
            val current = owners[owner] ?: HiddenAppOwnerState()
            val version = current.clearVersion ?: ++nextClearVersion
            owners[owner] = current.copy(boundPolicy = null, clearVersion = version)
            version
        }
    }

    private fun pendingClearVersion(owner: String): Long? =
        synchronized(stateLock) { owners[owner]?.clearVersion }

    private suspend fun clearReleasedRemoteTarget(owner: String, version: Long): Result<Unit, String> {
        val pending = pendingClearVersion(owner) ?: return Result.Success(Unit)
        return clearPendingRemoteTarget(owner, version, pending)
    }

    private suspend fun clearPendingRemoteTarget(owner: String, version: Long, pending: Long): Result<Unit, String> {
        if (pending != version) return Result.Success(Unit)
        return clearConnectedRemoteTarget(owner, version)
    }

    private suspend fun clearConnectedRemoteTarget(owner: String, version: Long): Result<Unit, String> {
        if (transport.requireConnected() is Result.Failure) {
            clearVersionIfMatches(owner, version)
            return Result.Success(Unit)
        }
        invalidateBindingOnDisconnect(owner, transport.clearTarget(owner))
            .handleFailure { return Result.Failure(it.message) }
        clearVersionIfMatches(owner, version)
        return Result.Success(Unit)
    }

    private suspend fun flushOwnerClear(owner: String): Result<Unit, DeviceError> {
        val pendingClear = pendingClearVersion(owner) ?: return Result.Success(Unit)
        invalidateBindingOnDisconnect(owner, transport.clearTarget(owner)).handleFailure { return Result.Failure(it) }
        clearVersionIfMatches(owner, pendingClear)
        return Result.Success(Unit)
    }

    private suspend fun flushClears(): Result<Unit, DeviceError> {
        val pending = synchronized(stateLock) {
            owners.entries.mapNotNull { entry -> entry.value.clearVersion?.let { entry.key to it } }
        }
        for ([released, version] in pending) {
            invalidateBindingOnDisconnect(released, transport.clearTarget(released)).handleFailure { return Result.Failure(it) }
            clearVersionIfMatches(released, version)
        }
        return Result.Success(Unit)
    }

    private fun clearVersionIfMatches(owner: String, version: Long) {
        synchronized(stateLock) {
            val current = owners[owner] ?: return
            clearOwnerVersionLocked(owner, current, version)
        }
    }

    private fun clearOwnerVersionLocked(owner: String, current: HiddenAppOwnerState, version: Long) {
        val clearVersion = current.clearVersion ?: return
        if (clearVersion == version) storeClearedOwnerLocked(owner, current.copy(clearVersion = null))
    }

    private fun storeClearedOwnerLocked(owner: String, updated: HiddenAppOwnerState) {
        if (isIdleHiddenOwner(updated)) {
            owners.remove(owner)
            pruneOwnerLockLocked(owner)
        } else {
            owners[owner] = updated
        }
    }

    private suspend fun ensureBound(owner: String, policy: DisplayPolicy): Result<Unit, DeviceError> = bindLock.withLock {
        val [alreadyBound, epochs] = readBindingSnapshot(owner, policy)
        if (alreadyBound) return@withLock Result.Success(Unit)
        invalidateBindingOnDisconnect(owner, transport.bindOwner(owner, policy)).handleFailure { return@withLock Result.Failure(it) }
        transport.requireConnected().handleFailure {
            invalidateBinding(owner)
            return@withLock Result.Failure(it)
        }
        commitBinding(owner, epochs.first, epochs.second, policy)
        Result.Success(Unit)
    }

    private fun readBindingSnapshot(owner: String, expected: DisplayPolicy): Pair<Boolean, Pair<Long, Long>> = synchronized(stateLock) {
        val current = owners.getOrPut(owner) { HiddenAppOwnerState() }
        (current.boundPolicy == expected) to (current.ownerEpoch to connectionEpoch)
    }

    private fun commitBinding(owner: String, bindEpoch: Long, bindConnEpoch: Long, policy: DisplayPolicy) {
        synchronized(stateLock) {
            val current = owners[owner] ?: return
            if ((current.ownerEpoch == bindEpoch) and (connectionEpoch == bindConnEpoch)) {
                owners[owner] = current.copy(boundPolicy = policy)
            }
        }
    }

    private fun cleanupUnfinishedLaunch(
        owner: String,
        pending: HiddenAppTarget,
        previous: HiddenAppTarget?,
        launchEpoch: Long,
        failure: DeviceError?,
        launchAttempted: Boolean,
    ) {
        synchronized(stateLock) {
            val current = owners[owner] ?: return
            if (isStalePendingLaunch(current, launchEpoch, pending)) return
            val resolved = resolveUnfinishedLaunch(previous, failure, pending)
            val nextClear = if (launchAttempted) ++nextClearVersion else current.clearVersion
            owners[owner] = current.copy(target = resolved, clearVersion = nextClear)
        }
    }

    private fun resolveDisplayAndGeneration(owner: String, policy: DisplayPolicy): Result<Pair<ActionDisplay, Long?>, DeviceError> {
        val current = synchronized(stateLock) { effectiveTarget(owners[owner]) }
        return resolveTargetDisplay(current, policy)
    }

    private fun resolveTargetDisplay(current: HiddenAppTarget?, policy: DisplayPolicy): Result<Pair<ActionDisplay, Long?>, DeviceError> = when (current) {
        is HiddenAppTarget.TakenOver -> Result.Failure(hiddenTakeoverError())
        is HiddenAppTarget.Hidden -> resolveHiddenDisplay().map { it to current.generation }
        is HiddenAppTarget.Unavailable -> Result.Failure(DeviceError(current.code, current.message))
        null -> resolvePhysicalDisplay(policy).map { it to null }
    }

    private fun resolveHiddenDisplay(): Result<ActionDisplay, DeviceError> =
        if (transport.requireConnected() is Result.Success) {
            Result.Success(ActionDisplay.Hidden)
        } else {
            Result.Failure(DeviceError("adb_disconnected", "The hidden display disconnected. Launch the app again."))
        }

    private fun resolvePhysicalDisplay(policy: DisplayPolicy): Result<ActionDisplay, DeviceError> =
        if (policy == DisplayPolicy.VirtualOnly) {
            Result.Failure(DeviceError("hidden_target_required", "Launch an app on a virtual display before using phone input or screenshots."))
        } else {
            Result.Success(ActionDisplay.Physical)
        }

    private fun resolveLaunchedTarget(current: HiddenAppOwnerState, launchConnEpoch: Long, targetGen: Long): HiddenAppTarget {
        if ((connectionEpoch != launchConnEpoch) or (transport.requireConnected() is Result.Failure)) {
            return HiddenAppTarget.Unavailable("adb_disconnected", "The hidden display disconnected. Launch the app again.")
        }
        return if (current.takenOverGeneration == targetGen) HiddenAppTarget.TakenOver(targetGen) else HiddenAppTarget.Hidden(targetGen)
    }

    private fun invalidateAllOnDisconnect() {
        synchronized(stateLock) {
            connectionEpoch += 1L
            for (entry in owners.entries) {
                val current = entry.value
                val nextTarget = if (current.target is HiddenAppTarget.Hidden) {
                    HiddenAppTarget.Unavailable("adb_disconnected", "The hidden display disconnected. Launch the app again.")
                } else current.target
                entry.setValue(current.copy(target = nextTarget, takenOverGeneration = null, boundPolicy = null))
            }
        }
    }

    private fun recordTakeover(owner: String, targetGen: Long) {
        synchronized(stateLock) {
            val current = owners[owner] ?: HiddenAppOwnerState()
            val merged = mergeTakeover(current.takenOverGeneration, targetGen)
            val updatedTarget = takeoverTarget(current.target, targetGen)
            owners[owner] = current.copy(target = updatedTarget, takenOverGeneration = merged)
        }
    }
}
