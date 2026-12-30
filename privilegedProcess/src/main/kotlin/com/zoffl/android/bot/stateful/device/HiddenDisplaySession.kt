package com.zoffl.android.bot.stateful.device

import android.os.SystemClock
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenCaptureResult
import com.zoffl.android.bot.gateway.device.HiddenDisplayDescription
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenDisplayLaunch
import com.zoffl.android.bot.gateway.device.HiddenOwnerDisplay
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.HiddenVirtualDisplayGateway
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.ResolvedLaunchActivity
import com.zoffl.android.bot.gateway.device.RunningTaskSummary
import com.zoffl.android.bot.gateway.device.matchesHiddenGeometry
import com.zoffl.android.bot.gateway.device.selectHiddenLaunchTarget
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import com.zoffl.android.bot.util.map
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class HiddenDisplaySessionState(
    val owner: String? = null,
    val generation: Long = 0L,
    val displayId: Int? = null,
    val taskId: Int? = null,
    val trackedTaskIds: Set<Int> = emptySet(),
    val alwaysOn: Boolean = false,
    val closed: Boolean = false,
)

class HiddenDisplaySession(
    private val tasks: HiddenTasks,
    private val displayGateway: HiddenVirtualDisplayGateway,
    private val shell: HiddenShell,
    private val dispatchers: AppDispatchers,
) {
    private data class CaptureSnapshot(val displayId: Int, val isVirtual: Boolean, val generation: Long)

    private val scope = CoroutineScope(Job() + dispatchers.io)
    private val sessionLock = Mutex()
    private val mutableState = MutableStateFlow(HiddenDisplaySessionState())
    val state: StateFlow<HiddenDisplaySessionState> = mutableState.asStateFlow()
    private val mutableTakeovers = MutableSharedFlow<HiddenTakeoverEvent>(32, 0, BufferOverflow.DROP_OLDEST)
    val takeovers: Flow<HiddenTakeoverEvent> = mutableTakeovers.asSharedFlow()

    private var idleJob: Job? = null

    suspend fun setAlwaysOn(enabled: Boolean) = withContext(dispatchers.io) {
        sessionLock.withLock { applyAlwaysOnLocked(enabled) }
    }

    private fun applyAlwaysOnLocked(enabled: Boolean) {
        val current = state.value
        if (current.closed) return
        mutableState.update { it.copy(alwaysOn = enabled) }
        updateIdleScheduleForAlwaysOnLocked(current, enabled)
    }

    private fun updateIdleScheduleForAlwaysOnLocked(current: HiddenDisplaySessionState, enabled: Boolean) {
        if (enabled) cancelIdleJobLocked()
        else if (shouldScheduleIdleDestroyLocked(current)) scheduleIdleDestroyLocked()
    }

    private fun shouldScheduleIdleDestroyLocked(current: HiddenDisplaySessionState): Boolean =
        isIdleVirtualDisplay(current) and (idleJob == null)

    private fun isIdleVirtualDisplay(current: HiddenDisplaySessionState): Boolean =
        (current.displayId != null) and (current.owner == null)

    suspend fun launchOnVirtualDisplay(requestedOwner: String, spec: IntentLaunchSpec): Result<HiddenDisplayLaunch, DeviceError> = withContext(dispatchers.io) {
        sessionLock.withLock {
            val current = state.value
            if (current.closed) return@withLock Result.Failure(DeviceError("hidden_launch_failed", "Hidden display session is closed."))
            current.displayId?.let { displayId ->
                val running = tasks.listRunningTasks().getOrElse { return@withLock Result.Failure(it) }
                if (hasTrackedTaskMovedLocked(displayId, running)) handleTakeoverLocked()
            }
            launchLocked(requestedOwner, spec)
        }
    }

    suspend fun pollDisplayTasks() = withContext(dispatchers.io) {
        sessionLock.withLock {
            val current = state.value
            if (current.closed) return@withLock
            val displayId = current.displayId ?: return@withLock
            val running = tasks.listRunningTasks().getOrElse { handleTakeoverLocked(); return@withLock }
            if (hasTrackedTaskMovedLocked(displayId, running)) handleTakeoverLocked()
            else recordTaskIdsLocked(running.filter { it.displayId == displayId })
        }
    }

    suspend fun releaseOwner(requestedOwner: String) = withContext(dispatchers.io) {
        sessionLock.withLock {
            val current = state.value
            if (!current.closed && current.owner == requestedOwner && current.displayId != null) releaseToIdleLocked()
        }
    }

    suspend fun releaseCurrentOwner() = withContext(dispatchers.io) {
        sessionLock.withLock {
            val current = state.value
            if (!current.closed && current.owner != null) releaseToIdleLocked()
        }
    }

    suspend fun destroyVirtualDisplay() = withContext(dispatchers.io) {
        sessionLock.withLock { if (!state.value.closed) destroyVirtualDisplayLocked() }
    }

    suspend fun describeDisplay(requestedOwner: String, expectedGeneration: Long?, virtualOnly: Boolean): Result<HiddenDisplayDescription, DeviceError> =
        withContext(dispatchers.io) {
            sessionLock.withLock { describeDisplayLocked(requestedOwner, expectedGeneration, virtualOnly) }
        }

    private suspend fun describeDisplayLocked(requestedOwner: String, expectedGeneration: Long?, virtualOnly: Boolean): Result<HiddenDisplayDescription, DeviceError> {
        if (state.value.closed) return closedTargetError()
        val owned = resolveOwnedDisplayLocked(requestedOwner, expectedGeneration, virtualOnly).getOrElse { return Result.Failure(it) }
        return readDescriptionForDisplay(owned)
    }

    private suspend fun readDescriptionForDisplay(owned: Int?): Result<HiddenDisplayDescription, DeviceError> {
        val geometry = displayGateway.readGeometry(owned ?: 0).getOrElse { return Result.Failure(it) }
        return Result.Success(HiddenDisplayDescription(geometry, taskIdForOwnedDisplay(owned)))
    }

    private fun taskIdForOwnedDisplay(owned: Int?): Int? = if (owned != null) state.value.taskId else null

    suspend fun captureDisplay(requestedOwner: String, expectedGeneration: Long?, virtualOnly: Boolean): Result<HiddenCaptureResult, DeviceError> =
        withContext(dispatchers.io) {
            val snapshot = sessionLock.withLock {
                if (state.value.closed) return@withLock closedTargetError()
                val owned = resolveOwnedDisplayLocked(requestedOwner, expectedGeneration, virtualOnly).getOrElse { return@withLock Result.Failure(it) }
                Result.Success(CaptureSnapshot(owned ?: 0, owned != null, state.value.generation))
            }.getOrElse { return@withContext Result.Failure(it) }
            executeCaptureForSnapshot(requestedOwner, snapshot)
        }

    suspend fun resolveDisplayForInput(
        requestedOwner: String,
        expectedGeneration: Long?,
        virtualOnly: Boolean,
        expectedGeometry: HiddenDisplayGeometry? = null,
        isTextInput: Boolean = false,
    ): Result<HiddenOwnerDisplay, DeviceError> = withContext(dispatchers.io) {
        sessionLock.withLock {
            if (state.value.closed) return@withLock closedTargetError()
            val owned = resolveOwnedDisplayLocked(requestedOwner, expectedGeneration, virtualOnly).getOrElse { return@withLock Result.Failure(it) }
            resolveGeometryForInputLocked(owned, expectedGeometry, isTextInput)
        }
    }

    suspend fun verifyDisplayOwnership(requestedOwner: String, expectedGeneration: Long?, virtualOnly: Boolean): Result<Unit, DeviceError> =
        withContext(dispatchers.io) {
            sessionLock.withLock {
                if (state.value.closed) return@withLock closedTargetError()
                resolveOwnedDisplayLocked(requestedOwner, expectedGeneration, virtualOnly).map {}
            }
        }

    suspend fun close() = withContext(NonCancellable + dispatchers.io) {
        val displayToClean = sessionLock.withLock {
            val current = state.value
            if (current.closed) return@withLock null
            cancelIdleJobLocked()
            mutableState.update {
                it.copy(owner = null, displayId = null, taskId = null, trackedTaskIds = emptySet(), closed = true)
            }
            current.displayId
        }
        scope.cancel()
        if (displayToClean != null) tasks.removeTasksOnDisplay(displayToClean).handleFailure { }
        displayGateway.close()
    }

    private suspend fun executeCaptureForSnapshot(requestedOwner: String, snapshot: CaptureSnapshot): Result<HiddenCaptureResult, DeviceError> {
        val captured = captureSnapshot(requestedOwner, snapshot).getOrElse { return Result.Failure(it) }
        return verifyAfterCapture(requestedOwner, snapshot).map { captured }
    }

    private suspend fun captureSnapshot(requestedOwner: String, snapshot: CaptureSnapshot): Result<HiddenCaptureResult, DeviceError> =
        if (snapshot.isVirtual) captureVirtualSnapshot(requestedOwner, snapshot)
        else displayGateway.capturePhysicalDisplay(snapshot.displayId)

    private suspend fun verifyAfterCapture(requestedOwner: String, snapshot: CaptureSnapshot): Result<Unit, DeviceError> =
        if (snapshot.isVirtual) verifyVirtualSnapshotLocked(requestedOwner, snapshot)
        else verifySessionOpenLocked()

    private suspend fun verifySessionOpenLocked(): Result<Unit, DeviceError> =
        sessionLock.withLock { if (state.value.closed) closedTargetError() else Result.Success(Unit) }

    private suspend fun captureVirtualSnapshot(requestedOwner: String, snapshot: CaptureSnapshot): Result<HiddenCaptureResult, DeviceError> {
        awaitFreshVirtualFrame(requestedOwner, snapshot).handleFailure { return Result.Failure(it) }
        val result = displayGateway.captureHiddenFrame(snapshot.displayId)
        if (result is Result.Failure && result.error.code == "display_unavailable") {
            verifyVirtualSnapshotLocked(requestedOwner, snapshot).handleFailure { return Result.Failure(it) }
        }
        return result
    }

    private suspend fun awaitFreshVirtualFrame(requestedOwner: String, snapshot: CaptureSnapshot): Result<Unit, DeviceError> {
        val deadline = SystemClock.uptimeMillis() + 3000
        while (SystemClock.uptimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            if (displayGateway.hasFreshFrame(snapshot.displayId)) return Result.Success(Unit)
            verifyVirtualSnapshotLocked(requestedOwner, snapshot).handleFailure { return Result.Failure(it) }
            delay(50.milliseconds)
        }
        return Result.Success(Unit)
    }

    private suspend fun verifyVirtualSnapshotLocked(requestedOwner: String, snapshot: CaptureSnapshot): Result<Unit, DeviceError> =
        sessionLock.withLock {
            val current = state.value
            if (current.closed) return@withLock closedTargetError()
            if (!isSnapshotCurrent(current, requestedOwner, snapshot)) return@withLock targetChangedError()
            verifyDisplayTasksLocked(snapshot.displayId)
        }

    private fun isSnapshotCurrent(current: HiddenDisplaySessionState, requestedOwner: String, snapshot: CaptureSnapshot): Boolean =
        (current.owner == requestedOwner) and matchesDisplayId(current.displayId, snapshot.displayId) and (current.generation == snapshot.generation)

    private fun matchesDisplayId(actual: Int?, expected: Int): Boolean = actual == expected

    private suspend fun resolveGeometryForInputLocked(ownedDisplay: Int?, expectedGeometry: HiddenDisplayGeometry?, isTextInput: Boolean): Result<HiddenOwnerDisplay, DeviceError> {
        val displayId = ownedDisplay ?: 0
        val geometry = readInputDisplayGeometryLocked(displayId, ownedDisplay, isTextInput).getOrElse { return Result.Failure(it) }
        return validateExpectedGeometry(displayId, ownedDisplay, geometry, expectedGeometry)
    }

    private suspend fun readInputDisplayGeometryLocked(displayId: Int, ownedDisplay: Int?, isTextInput: Boolean): Result<HiddenDisplayGeometry, DeviceError> =
        finishInputDisplayGeometryLocked(displayGateway.readGeometry(displayId), ownedDisplay, isTextInput)

    private suspend fun finishInputDisplayGeometryLocked(read: Result<HiddenDisplayGeometry, DeviceError>, ownedDisplay: Int?, isTextInput: Boolean): Result<HiddenDisplayGeometry, DeviceError> =
        if (read is Result.Failure) handleInputGeometryFailureLocked(ownedDisplay, isTextInput, read.error) else read

    private suspend fun handleInputGeometryFailureLocked(ownedDisplay: Int?, isTextInput: Boolean, error: DeviceError): Result<HiddenDisplayGeometry, DeviceError> =
        if (ownedDisplay == null) Result.Failure(error) else verifyTasksOnGeometryFailureLocked(ownedDisplay, isTextInput, error)

    private suspend fun verifyTasksOnGeometryFailureLocked(ownedDisplay: Int, isTextInput: Boolean, error: DeviceError): Result<HiddenDisplayGeometry, DeviceError> =
        if (!(isTextInput and (error.code == "display_unavailable"))) Result.Failure(error) else verifyDisplayTasksForGeometryErrorLocked(ownedDisplay, error)

    private suspend fun verifyDisplayTasksForGeometryErrorLocked(ownedDisplay: Int, error: DeviceError): Result<HiddenDisplayGeometry, DeviceError> {
        verifyDisplayTasksLocked(ownedDisplay).handleFailure { return Result.Failure(it) }
        return Result.Failure(error)
    }

    private fun validateExpectedGeometry(displayId: Int, ownedDisplay: Int?, geometry: HiddenDisplayGeometry, expectedGeometry: HiddenDisplayGeometry?): Result<HiddenOwnerDisplay, DeviceError> =
        if (isStaleGeometry(expectedGeometry, geometry)) Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
        else Result.Success(HiddenOwnerDisplay(displayId, ownedDisplay != null, geometry))

    private fun isStaleGeometry(expected: HiddenDisplayGeometry?, actual: HiddenDisplayGeometry): Boolean =
        expected != null && !matchesHiddenGeometry(expected, actual)

    private suspend fun launchLocked(requestedOwner: String, spec: IntentLaunchSpec): Result<HiddenDisplayLaunch, DeviceError> {
        val resolved = tasks.resolveActivity(spec).getOrElse { return Result.Failure(it) }
        val current = state.value
        if (current.owner != null && current.owner != requestedOwner) return Result.Failure(DeviceError("busy", "busy"))
        val continuing = (current.owner == requestedOwner) and (current.displayId != null)
        val displayId = acquireDisplayLocked().getOrElse { return Result.Failure(it) }
        cancelIdleJobLocked()
        mutableState.update { it.copy(owner = requestedOwner, generation = it.generation + 1L) }
        return executeLaunchLocked(displayId, spec, resolved, continuing)
    }

    private suspend fun acquireDisplayLocked(): Result<Int, DeviceError> {
        state.value.displayId?.let { return Result.Success(it) }
        val createdId = displayGateway.ensureDisplay().getOrElse { return Result.Failure(it) }
        mutableState.update { it.copy(displayId = createdId, taskId = null, trackedTaskIds = emptySet()) }
        return Result.Success(createdId)
    }

    private suspend fun executeLaunchLocked(displayId: Int, spec: IntentLaunchSpec, resolved: ResolvedLaunchActivity, continuing: Boolean): Result<HiddenDisplayLaunch, DeviceError> {
        var launched = false
        return try {
            val result = launchAndAwaitHiddenTaskLocked(displayId, spec, resolved)
            launched = result is Result.Success
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden app launch failed."))
        } finally {
            if (!launched && !continuing) releaseToIdleLocked()
        }
    }

    private suspend fun launchAndAwaitHiddenTaskLocked(displayId: Int, spec: IntentLaunchSpec, resolved: ResolvedLaunchActivity): Result<HiddenDisplayLaunch, DeviceError> {
        val currentTasks = tasks.listRunningTasks().getOrElse { return Result.Failure(it) }
        val selection = selectHiddenLaunchTarget(currentTasks, tasks.resolveTaskAffinities(currentTasks), displayId, spec, resolved)
        if (!selection.alreadyTop) displayGateway.discardFramesBeforeNow()
        selection.bringToFrontTaskId?.let { return bringTaskToFrontLocked(displayId, it) }
        selection.startInTaskId?.let { return startActivityInTaskLocked(displayId, spec, it) }
        return startFreshActivityLocked(displayId, resolved, selection.createSeparateTask, selection.targetAffinity)
    }

    private suspend fun bringTaskToFrontLocked(displayId: Int, taskId: Int): Result<HiddenDisplayLaunch, DeviceError> {
        tasks.moveTaskToFront(taskId, displayId).handleFailure { return Result.Failure(it.copy(code = "hidden_launch_failed")) }
        return awaitAndSelectTaskLocked(displayId, "Android did not bring the app to the front on the hidden display.") { onDisplay, _ ->
            onDisplay.firstOrNull()?.takeIf { it.taskId == taskId }
        }
    }

    private suspend fun startActivityInTaskLocked(displayId: Int, spec: IntentLaunchSpec, taskId: Int): Result<HiddenDisplayLaunch, DeviceError> {
        tasks.startActivity(spec, displayId, taskId).handleFailure { return Result.Failure(it.copy(code = "hidden_launch_failed")) }
        return awaitAndSelectTaskLocked(displayId, "Android did not start the app on the hidden display.") { onDisplay, _ ->
            onDisplay.firstOrNull { it.taskId == taskId }
        }
    }

    private suspend fun startFreshActivityLocked(displayId: Int, resolved: ResolvedLaunchActivity, createSeparateTask: Boolean, targetAffinity: String): Result<HiddenDisplayLaunch, DeviceError> {
        val uri = if (createSeparateTask) resolved.separateTaskLaunchUri else resolved.launchUri
        shell.run("am", "start", "-W", "--display", displayId.toString(), uri).map {}
            .handleFailure { return Result.Failure(it.copy(code = "hidden_launch_failed")) }
        return awaitAndSelectTaskLocked(displayId, "Android did not start the app on the hidden display.") { onDisplay, affinities ->
            onDisplay.firstOrNull { affinities[it.taskId] == targetAffinity }
        }
    }

    private suspend fun awaitAndSelectTaskLocked(
        displayId: Int,
        timeoutMessage: String,
        select: (List<RunningTaskSummary>, Map<Int, String>) -> RunningTaskSummary?,
    ): Result<HiddenDisplayLaunch, DeviceError> {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (SystemClock.uptimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val onDisplay = tasks.listRunningTasks().getOrElse { return Result.Failure(it) }.filter { it.displayId == displayId }
            recordTaskIdsLocked(onDisplay)
            val matched = select(onDisplay, tasks.resolveTaskAffinities(onDisplay))
            if (matched != null) {
                mutableState.update { it.copy(taskId = matched.taskId) }
                val geometry = displayGateway.readGeometry(displayId).getOrElse { return Result.Failure(it) }
                return Result.Success(HiddenDisplayLaunch(geometry, matched.taskId, true, state.value.generation))
            }
            delay(50.milliseconds)
        }
        return Result.Failure(DeviceError("hidden_launch_failed", timeoutMessage))
    }

    private suspend fun resolveOwnedDisplayLocked(requestedOwner: String, expectedGeneration: Long?, virtualOnly: Boolean): Result<Int?, DeviceError> {
        val current = state.value
        val owned = ownedDisplayId(current, requestedOwner)
        validateTargetGenerationLocked(current, owned, expectedGeneration).handleFailure { return Result.Failure(it) }
        validateVirtualOnlyLocked(owned, virtualOnly).handleFailure { return Result.Failure(it) }
        return verifyOwnedDisplayLocked(owned)
    }

    private fun ownedDisplayId(current: HiddenDisplaySessionState, requestedOwner: String): Int? =
        if (current.owner == requestedOwner) current.displayId else null

    private fun validateTargetGenerationLocked(current: HiddenDisplaySessionState, owned: Int?, expectedGeneration: Long?): Result<Unit, DeviceError> {
        if (expectedGeneration == null) return Result.Success(Unit)
        return if (matchesTargetGeneration(current, owned, expectedGeneration)) Result.Success(Unit) else targetChangedError()
    }

    private fun matchesTargetGeneration(current: HiddenDisplaySessionState, owned: Int?, expectedGeneration: Long): Boolean =
        (owned != null) and (current.generation == expectedGeneration)

    private fun validateVirtualOnlyLocked(owned: Int?, virtualOnly: Boolean): Result<Unit, DeviceError> {
        if (!virtualOnly) return Result.Success(Unit)
        return if (isVirtualDisplayId(owned)) Result.Success(Unit)
        else Result.Failure(DeviceError("hidden_target_required", "Launch an app on a virtual display first."))
    }

    private fun isVirtualDisplayId(owned: Int?): Boolean = owned != null && owned > 0

    private suspend fun verifyOwnedDisplayLocked(owned: Int?): Result<Int?, DeviceError> {
        if (owned == null) return Result.Success(null)
        return verifyDisplayTasksLocked(owned).map { owned }
    }

    private suspend fun verifyDisplayTasksLocked(displayId: Int): Result<Unit, DeviceError> {
        val current = tasks.listRunningTasks().getOrElse { return Result.Failure(it) }
        if (hasTrackedTaskMovedLocked(displayId, current)) {
            handleTakeoverLocked()
            return Result.Failure(DeviceError("user_takeover", "user_takeover"))
        }
        return if (current.any { it.displayId == displayId }) Result.Success(Unit)
        else Result.Failure(DeviceError("hidden_target_required", "hidden_target_required"))
    }

    private fun recordTaskIdsLocked(onDisplay: List<RunningTaskSummary>) {
        if (onDisplay.isEmpty()) return
        val ids = onDisplay.map { it.taskId }
        mutableState.update { it.copy(trackedTaskIds = it.trackedTaskIds + ids) }
    }

    private fun hasTrackedTaskMovedLocked(displayId: Int, current: List<RunningTaskSummary>): Boolean {
        val tracked = state.value.trackedTaskIds
        return current.any { (it.taskId in tracked) and (it.displayId != displayId) }
    }

    private suspend fun handleTakeoverLocked() {
        val current = state.value
        current.owner?.let { mutableTakeovers.tryEmit(HiddenTakeoverEvent(it, current.generation)) }
        destroyVirtualDisplayLocked()
    }

    private suspend fun destroyVirtualDisplayLocked() = withContext(NonCancellable) {
        cancelIdleJobLocked()
        val oldDisplay = state.value.displayId
        mutableState.update {
            it.copy(owner = null, displayId = null, taskId = null, trackedTaskIds = emptySet(), generation = it.generation + 1L)
        }
        if (oldDisplay != null) {
            tasks.removeTasksOnDisplay(oldDisplay).handleFailure { }
            displayGateway.destroyDisplay()
        }
    }

    private fun releaseToIdleLocked() {
        cancelIdleJobLocked()
        mutableState.update { it.copy(owner = null, generation = it.generation + 1L) }
        if (!state.value.alwaysOn) scheduleIdleDestroyLocked()
    }

    private fun cancelIdleJobLocked() {
        idleJob?.cancel()
        idleJob = null
    }

    private fun scheduleIdleDestroyLocked() {
        val expectedGeneration = state.value.generation
        cancelIdleJobLocked()
        idleJob = scope.launch { runIdleDestroy(expectedGeneration) }
    }

    private suspend fun runIdleDestroy(expectedGeneration: Long) {
        try {
            delay(60_000.milliseconds)
            sessionLock.withLock { destroyIfStillIdleLocked(expectedGeneration) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log { error.message ?: "Hidden display idle destroy failed." }
        }
    }

    private suspend fun destroyIfStillIdleLocked(expectedGeneration: Long) {
        if (!shouldDestroyIdleDisplayLocked(state.value, expectedGeneration)) return
        idleJob = null
        destroyVirtualDisplayLocked()
    }

    private fun shouldDestroyIdleDisplayLocked(current: HiddenDisplaySessionState, expectedGeneration: Long): Boolean =
        isSessionActiveForIdleDestroy(current) and isUnownedAtGeneration(current, expectedGeneration)

    private fun isSessionActiveForIdleDestroy(current: HiddenDisplaySessionState): Boolean =
        !(current.closed or current.alwaysOn)

    private fun isUnownedAtGeneration(current: HiddenDisplaySessionState, expectedGeneration: Long): Boolean =
        (current.owner == null) and matchesExpectedGeneration(current, expectedGeneration)

    private fun matchesExpectedGeneration(current: HiddenDisplaySessionState, expectedGeneration: Long): Boolean =
        current.generation == expectedGeneration

    private fun <T> targetChangedError(): Result<T, DeviceError> =
        Result.Failure(DeviceError("hidden_target_required", "The hidden target changed. Launch the app again."))

    private fun <T> closedTargetError(): Result<T, DeviceError> =
        Result.Failure(DeviceError("hidden_target_required", "Hidden display session is closed."))
}
