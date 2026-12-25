package com.zoffl.android.bot.gateway.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import java.io.Closeable
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class HiddenDisplayController(
    private val context: Context,
    private val tasks: HiddenTasks,
    handler: Handler,
    inputMethod: String,
    private val shell: HiddenShell,
    private val ioDispatcher: CoroutineDispatcher,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val poolLock = Mutex()
    private val mutableTakeovers = MutableSharedFlow<HiddenTakeoverEvent>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val takeovers: Flow<HiddenTakeoverEvent> = mutableTakeovers.asSharedFlow()
    private val mutablePreviewEvents = MutableSharedFlow<HiddenPreviewEvent>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val previewEvents: Flow<HiddenPreviewEvent> = mutablePreviewEvents.asSharedFlow()
    private val previewCoordinator = HiddenPreviewCoordinator { mutablePreviewEvents.tryEmit(it) }
    private val displayFactory = HiddenVirtualDisplayFactory(context, handler, inputMethod, shell)

    private var target: HiddenDisplayTarget? = null
    private var owner: String? = null
    private var generation: Long = 0L
    @Volatile private var alwaysOn = false
    private var idleJob: Job? = null

    init {
        scope.launch { previewCoordinator.runLoop() }
    }

    fun setPreviewSink(sink: PreviewFrameSink?) {
        previewCoordinator.setSink(sink)
    }

    suspend fun launchChecked(requestedOwner: String, spec: IntentLaunchSpec): Result<HiddenDisplayLaunch, DeviceError> = withContext(ioDispatcher) {
        poolLock.withLock {
            target?.let { active ->
                val current = tasks.tasks().getOrElse { return@withLock Result.Failure(it) }
                if (hasHiddenTargetMoved(active, current)) takeoverLocked(active)
            }
            launchLocked(requestedOwner, spec)
        }
    }

    suspend fun monitor() = withContext(ioDispatcher) {
        poolLock.withLock {
            val active = target ?: return@withLock
            val current = tasks.tasks().getOrElse { takeoverLocked(active); return@withLock }
            if (hasHiddenTargetMoved(active, current)) takeoverLocked(active)
            else current.filter { it.displayId == active.displayId() }.forEach { active.recordTask(it.taskId) }
        }
    }

    fun isAlwaysOn(): Boolean = alwaysOn

    suspend fun setAlwaysOn(enabled: Boolean) = withContext(ioDispatcher) {
        poolLock.withLock { setAlwaysOnLocked(enabled) }
    }

    private fun setAlwaysOnLocked(enabled: Boolean) {
        alwaysOn = enabled
        if (enabled) {
            cancelIdleJobLocked()
        } else if (shouldScheduleIdleDestroyLocked()) {
            scheduleIdleDestroyLocked()
        }
    }

    private fun cancelIdleJobLocked() {
        idleJob?.cancel()
        idleJob = null
    }

    private fun shouldScheduleIdleDestroyLocked(): Boolean =
        target != null && owner == null && idleJob == null

    suspend fun releaseOwner(requestedOwner: String) = withContext(ioDispatcher) {
        poolLock.withLock {
            if (owner != requestedOwner || target == null) return@withLock
            releaseToIdleLocked()
        }
    }

    suspend fun releaseCurrentOwner() = withContext(ioDispatcher) {
        poolLock.withLock {
            if (owner != null) releaseToIdleLocked()
        }
    }

    suspend fun destroyPool() = withContext(ioDispatcher) {
        poolLock.withLock { destroyPoolLocked() }
    }

    suspend fun describeOwner(requestedOwner: String, expectedGeneration: Long?, strictVirtual: Boolean): Result<HiddenDisplayDescription, DeviceError> =
        withContext(ioDispatcher) {
            poolLock.withLock {
                val active = requireOwnedLocked(requestedOwner, expectedGeneration, strictVirtual).getOrElse { return@withLock Result.Failure(it) }
                val displayId = active?.displayId() ?: 0
                val geom = readHiddenDisplayGeometry(context, displayId).getOrElse { return@withLock Result.Failure(it) }
                Result.Success(HiddenDisplayDescription(geom, active?.taskId()))
            }
        }

    suspend fun resolveDisplayForInput(
        requestedOwner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
        expectedGeometry: HiddenDisplayGeometry? = null,
        isTextInput: Boolean = false,
    ): Result<HiddenOwnerDisplay, DeviceError> = withContext(ioDispatcher) {
        resolveDisplayForInputWithLock(requestedOwner, expectedGeneration, strictVirtual, expectedGeometry, isTextInput)
    }

    private suspend fun resolveDisplayForInputWithLock(
        requestedOwner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        isTextInput: Boolean,
    ): Result<HiddenOwnerDisplay, DeviceError> = poolLock.withLock {
        resolveDisplayForInputLocked(requestedOwner, expectedGeneration, strictVirtual, expectedGeometry, isTextInput)
    }

    private suspend fun resolveDisplayForInputLocked(
        requestedOwner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        isTextInput: Boolean,
    ): Result<HiddenOwnerDisplay, DeviceError> {
        val active = requireOwnedLocked(requestedOwner, expectedGeneration, strictVirtual).getOrElse { return Result.Failure(it) }
        return resolveHiddenDisplayForInput(context, active, expectedGeometry, isTextInput, ::guardLocked)
    }

    suspend fun guardOwner(requestedOwner: String): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        poolLock.withLock {
            val active = if (owner == requestedOwner) target else null
            if (active != null) guardLocked(active) else Result.Success(Unit)
        }
    }

    suspend fun capture(requestedOwner: String, expectedGeneration: Long?, strictVirtual: Boolean): Result<HiddenCaptureResult, DeviceError> =
        withContext(ioDispatcher) {
            captureOnIo(requestedOwner, expectedGeneration, strictVirtual)
        }

    private suspend fun captureOnIo(
        requestedOwner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
    ): Result<HiddenCaptureResult, DeviceError> {
        val active = acquireOwnedForCapture(requestedOwner, expectedGeneration, strictVirtual).getOrElse { return Result.Failure(it) }
        return executeHiddenCapture(context, active) { poolLock.withLock { guardLocked(it) } }
    }

    private suspend fun acquireOwnedForCapture(
        requestedOwner: String,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
    ): Result<HiddenDisplayTarget?, DeviceError> = poolLock.withLock {
        requireOwnedLocked(requestedOwner, expectedGeneration, strictVirtual)
    }

    override fun close() {
        previewCoordinator.close()
        idleJob?.cancel()
        idleJob = null
        scope.cancel()
        val old = target
        target = null
        owner = null
        old?.let {
            tasks.removeTasksOnDisplay(it.displayId())
            captureResult({}) { it.close() }.handleFailure { }
        }
        displayFactory.closeVirtualDevice()
    }

    private suspend fun launchLocked(requestedOwner: String, spec: IntentLaunchSpec): Result<HiddenDisplayLaunch, DeviceError> {
        val prepared = prepareLaunchIntent(requestedOwner, spec).getOrElse { return Result.Failure(it) }
        val continuing = isContinuingOwnerLocked(requestedOwner)
        val acquired = acquireTargetLocked().getOrElse { return Result.Failure(it) }
        claimOwnerLocked(requestedOwner)
        return executeLaunchLocked(acquired, spec, prepared.first, prepared.second, continuing)
    }

    private fun prepareLaunchIntent(requestedOwner: String, spec: IntentLaunchSpec): Result<Pair<Intent, ComponentName>, DeviceError> {
        val intent = HiddenIntents.build(context, spec).getOrElse { return Result.Failure(it) }
        val resolved = intent.resolveActivity(context.packageManager)
            ?: return Result.Failure(DeviceError("hidden_launch_failed", "No app can open the hidden intent."))
        if (owner != null && owner != requestedOwner) return Result.Failure(DeviceError("busy", "busy"))
        return Result.Success(intent to resolved)
    }

    private fun isContinuingOwnerLocked(requestedOwner: String): Boolean =
        owner == requestedOwner && target != null

    private suspend fun acquireTargetLocked(): Result<HiddenDisplayTarget, DeviceError> {
        val existing = target
        if (existing != null) return Result.Success(existing)
        val created = displayFactory.createDisplay { previewCoordinator.notifyFrame() }
            .getOrElse { return Result.Failure(it) }
        target = created
        previewCoordinator.setTarget(created)
        return Result.Success(created)
    }

    private fun claimOwnerLocked(requestedOwner: String) {
        owner = requestedOwner
        generation += 1L
        cancelIdleJobLocked()
    }

    private suspend fun executeLaunchLocked(
        acquired: HiddenDisplayTarget,
        spec: IntentLaunchSpec,
        intent: Intent,
        resolved: ComponentName,
        continuing: Boolean,
    ): Result<HiddenDisplayLaunch, DeviceError> {
        var launched = false
        return try {
            val result = launchAndAwaitHiddenTaskLocked(acquired, spec, intent, resolved)
            launched = result is Result.Success
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(DeviceError("hidden_launch_failed", error.message ?: "Hidden app launch failed."))
        } finally {
            finalizeLaunchLocked(launched, continuing)
        }
    }

    private fun finalizeLaunchLocked(launched: Boolean, continuing: Boolean) {
        if (!launched && !continuing) releaseToIdleLocked()
    }

    private suspend fun launchAndAwaitHiddenTaskLocked(
        acquired: HiddenDisplayTarget,
        spec: IntentLaunchSpec,
        intent: Intent,
        resolved: ComponentName,
    ): Result<HiddenDisplayLaunch, DeviceError> {
        val currentTasks = tasks.tasks().getOrElse { return Result.Failure(it) }
        return when (val plan = planHiddenLaunch(context, currentTasks, acquired.displayId(), spec, intent, resolved)) {
            is HiddenLaunchPlan.BringToFront -> bringHiddenTaskToFrontLocked(acquired, plan)
            is HiddenLaunchPlan.StartInTask -> startInHiddenTaskLocked(acquired, intent, plan)
            is HiddenLaunchPlan.StartActivity -> startHiddenActivityLocked(acquired, intent, plan)
        }
    }

    private suspend fun bringHiddenTaskToFrontLocked(
        acquired: HiddenDisplayTarget,
        plan: HiddenLaunchPlan.BringToFront,
    ): Result<HiddenDisplayLaunch, DeviceError> {
        if (!plan.alreadyTop) acquired.expectFreshFrame()
        tasks.moveTaskToFront(plan.taskId, acquired.displayId())
            .handleFailure { return Result.Failure(it.copy(code = "hidden_launch_failed")) }
        return awaitAndSelectTaskLocked(acquired, "Android did not bring the app to the front on the hidden display.") { onDisplay ->
            onDisplay.firstOrNull()?.takeIf { it.taskId == plan.taskId }
        }
    }

    private suspend fun startInHiddenTaskLocked(
        acquired: HiddenDisplayTarget,
        intent: Intent,
        plan: HiddenLaunchPlan.StartInTask,
    ): Result<HiddenDisplayLaunch, DeviceError> {
        if (!plan.alreadyTop) acquired.expectFreshFrame()
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        tasks.startActivityInTask(intent, acquired.displayId(), plan.taskId)
            .handleFailure { return Result.Failure(it.copy(code = "hidden_launch_failed")) }
        return awaitAndSelectTaskLocked(acquired, "Android did not start the app on the hidden display.") { onDisplay ->
            onDisplay.firstOrNull { it.taskId == plan.taskId }
        }
    }

    private suspend fun startHiddenActivityLocked(
        acquired: HiddenDisplayTarget,
        intent: Intent,
        plan: HiddenLaunchPlan.StartActivity,
    ): Result<HiddenDisplayLaunch, DeviceError> {
        if (!plan.alreadyTop) acquired.expectFreshFrame()
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or if (plan.createSeparateTask) Intent.FLAG_ACTIVITY_MULTIPLE_TASK else 0)
        shell.command("am", "start", "-W", "--display", acquired.displayId().toString(), intent.toUri(Intent.URI_INTENT_SCHEME)).map {}
            .handleFailure { return Result.Failure(it.copy(code = "hidden_launch_failed")) }
        return awaitAndSelectTaskLocked(acquired, "Android did not start the app on the hidden display.") { onDisplay ->
            onDisplay.firstOrNull { taskMatchesAffinity(context, it, plan.targetAffinity) }
        }
    }

    private suspend fun awaitAndSelectTaskLocked(
        acquired: HiddenDisplayTarget,
        timeoutMessage: String,
        select: (List<RunningTaskSummary>) -> RunningTaskSummary?,
    ): Result<HiddenDisplayLaunch, DeviceError> {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (SystemClock.uptimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val currentTasks = tasks.tasks().getOrElse { return Result.Failure(it) }
            val onDisplay = currentTasks.filter { it.displayId == acquired.displayId() }
            onDisplay.forEach { acquired.recordTask(it.taskId) }
            val matched = select(onDisplay)
            if (matched != null) {
                acquired.recordTask(matched.taskId, selected = true)
                val geom = readHiddenDisplayGeometry(context, acquired.displayId()).getOrElse { return Result.Failure(it) }
                return Result.Success(HiddenDisplayLaunch(geom, acquired.taskId(), true, generation))
            }
            delay(50.milliseconds)
        }
        return Result.Failure(DeviceError("hidden_launch_failed", timeoutMessage))
    }

    private suspend fun requireOwnedLocked(requestedOwner: String, expectedGeneration: Long?, strictVirtual: Boolean): Result<HiddenDisplayTarget?, DeviceError> {
        val active = activeTargetForOwnerLocked(requestedOwner)
        validateTargetRequirementsLocked(active, expectedGeneration, strictVirtual).handleFailure { return Result.Failure(it) }
        if (active != null) guardLocked(active).handleFailure { return Result.Failure(it) }
        return Result.Success(active)
    }

    private fun activeTargetForOwnerLocked(requestedOwner: String): HiddenDisplayTarget? =
        if (owner == requestedOwner) target else null

    private fun validateTargetRequirementsLocked(
        active: HiddenDisplayTarget?,
        expectedGeneration: Long?,
        strictVirtual: Boolean,
    ): Result<Unit, DeviceError> {
        if (isGenerationMismatchLocked(active, expectedGeneration)) {
            return Result.Failure(DeviceError("hidden_target_required", "The hidden target changed. Launch the app again."))
        }
        if (isMissingVirtualDisplay(active, strictVirtual)) {
            return Result.Failure(DeviceError("hidden_target_required", "Launch an app on a virtual display first."))
        }
        return Result.Success(Unit)
    }

    private fun isGenerationMismatchLocked(active: HiddenDisplayTarget?, expectedGeneration: Long?): Boolean =
        expectedGeneration != null && (active == null || generation != expectedGeneration)

    private fun isMissingVirtualDisplay(active: HiddenDisplayTarget?, strictVirtual: Boolean): Boolean =
        strictVirtual && (active == null || active.displayId() <= 0)

    private suspend fun guardLocked(active: HiddenDisplayTarget): Result<Unit, DeviceError> {
        val current = tasks.tasks().getOrElse { return Result.Failure(it) }
        if (active.isTakenOver() || hasHiddenTargetMoved(active, current)) {
            takeoverLocked(active)
            return Result.Failure(DeviceError("user_takeover", "user_takeover"))
        }
        if (current.any { it.displayId == active.displayId() }) return Result.Success(Unit)
        return Result.Failure(DeviceError("hidden_target_required", "hidden_target_required"))
    }

    private fun takeoverLocked(active: HiddenDisplayTarget) {
        active.takeOver()
        owner?.let { mutableTakeovers.tryEmit(HiddenTakeoverEvent(it, generation)) }
        destroyPoolLocked()
    }

    private fun destroyPoolLocked() {
        idleJob?.cancel()
        idleJob = null
        val old = target
        target = null
        previewCoordinator.setTarget(null)
        owner = null
        generation += 1L
        old?.let {
            tasks.removeTasksOnDisplay(it.displayId())
            captureResult({}) { it.close() }.handleFailure { }
        }
        previewCoordinator.notifyFrame()
    }

    private fun releaseToIdleLocked() {
        owner = null
        generation += 1L
        idleJob?.cancel()
        idleJob = null
        if (!alwaysOn) scheduleIdleDestroyLocked()
    }

    private fun scheduleIdleDestroyLocked() {
        val expectedGen = generation
        idleJob?.cancel()
        idleJob = scope.launch { runIdleDestroy(expectedGen) }
    }

    private suspend fun runIdleDestroy(expectedGen: Long) {
        delay(60_000.milliseconds)
        poolLock.withLock { destroyIfStillIdleLocked(expectedGen) }
    }

    private fun destroyIfStillIdleLocked(expectedGen: Long) {
        if (owner == null && generation == expectedGen && !alwaysOn) {
            idleJob = null
            destroyPoolLocked()
        }
    }
}
