package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class ActionDisplay { Physical, Hidden }

fun requestedIntentDisplay(hidden: Boolean?): ActionDisplay = if (hidden == false) ActionDisplay.Physical else ActionDisplay.Hidden

data class LaunchResult(val hidden: Boolean, val displayId: Int? = null, val taskId: Int? = null)

class HiddenApps(private val transport: AdbTransport, dispatchers: AppDispatchers) {
    private sealed interface Target {
        data class Hidden(val connectionGeneration: Long, val generation: Long) : Target
        data class TakenOver(val connectionGeneration: Long, val generation: Long) : Target
        data class Unavailable(val code: String, val message: String) : Target
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val launchLock = Mutex()
    private val bindLock = Mutex()
    private val targets = ConcurrentHashMap<String, Target>()
    private val takenOver = ConcurrentHashMap<String, Pair<Long, Long>>()
    private val boundOwners = ConcurrentHashMap<String, Long>()
    private val clearVersions = ConcurrentHashMap<String, Long>()
    private val nextClearVersion = AtomicLong(0L)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.events.collect { event ->
                if (event is AdbTransportEvent.TargetTakenOver) {
                    recordTakeover(event.owner, event.connectionGeneration, event.targetGeneration)
                }
            }
        }
    }

    suspend fun launch(owner: String, policy: DisplayPolicy, spec: IntentLaunchSpec): Result<LaunchResult, DeviceError> = launchLock.withLock {
        val previous = target(owner)
        val generation = transport.status().generation
        var failure: DeviceError? = null
        val pending = Target.Unavailable("hidden_launch_failed", "Hidden app launch did not finish.")
        targets[owner] = pending
        try {
            transport.requireConnected().handleFailure { failure = it; return@withLock Result.Failure(it) }
            flushClears().handleFailure { failure = it; return@withLock Result.Failure(it) }
            ensureBound(owner, policy).handleFailure { failure = it; return@withLock Result.Failure(it) }
            val launched = transport.launchHidden(owner, spec).getOrElse { failure = it; return@withLock Result.Failure(it) }
            val accepted = targets.compute(owner) { _, _ ->
                resolveLaunchedTarget(owner, generation, launched.generation)
            }!!
            when (accepted) {
                is Target.Hidden -> Result.Success(LaunchResult(true, launched.geometry.displayId, launched.taskId))
                is Target.TakenOver -> { val error = takeover(); failure = error; Result.Failure(error) }
                is Target.Unavailable -> { val error = DeviceError(accepted.code, accepted.message); failure = error; Result.Failure(error) }
            }
        } finally {
            finishLaunch(owner, pending, previous, generation, failure)
        }
    }

    suspend fun launchVisible(owner: String, policy: DisplayPolicy, spec: IntentLaunchSpec): Result<LaunchResult, DeviceError> = launchLock.withLock {
        transport.requireConnected().handleFailure { return@withLock Result.Failure(it) }
        ensureBound(owner, policy).handleFailure { return@withLock Result.Failure(it) }
        transport.launchVisible(owner, spec).handleFailure { return@withLock Result.Failure(it) }
        targets.remove(owner)
        takenOver.remove(owner)
        clearVersions.remove(owner)
        Result.Success(LaunchResult(false))
    }

    fun checkAvailable(owner: String, policy: DisplayPolicy): Result<Unit, DeviceError> = resolveDisplay(owner, policy).map {}

    fun resolveDisplay(owner: String, policy: DisplayPolicy): Result<ActionDisplay, DeviceError> =
        when (val current = target(owner)) {
            is Target.TakenOver -> Result.Failure(takeover())
            is Target.Hidden -> resolveHiddenDisplay(current)
            is Target.Unavailable -> Result.Failure(DeviceError(current.code, current.message))
            null -> resolvePhysicalDisplay(policy)
        }

    private fun resolveHiddenDisplay(current: Target.Hidden): Result<ActionDisplay, DeviceError> {
        val status = transport.status()
        return if (current.connectionGeneration == status.generation && status is AdbTransportStatus.Connected) {
            Result.Success(ActionDisplay.Hidden)
        } else {
            Result.Failure(DeviceError("adb_disconnected", "The hidden display disconnected. Launch the app again."))
        }
    }

    private fun resolvePhysicalDisplay(policy: DisplayPolicy): Result<ActionDisplay, DeviceError> =
        if (policy == DisplayPolicy.VirtualOnly) {
            Result.Failure(DeviceError("hidden_target_required", "Launch an app on a virtual display before using phone input or screenshots."))
        } else {
            Result.Success(ActionDisplay.Physical)
        }

    fun clear(owner: String) {
        targets.remove(owner)
        takenOver.remove(owner)
        clearVersions[owner] = nextClearVersion.incrementAndGet()
    }

    suspend fun release(owner: String) {
        clear(owner)
        boundOwners.remove(owner)
        val version = clearVersions[owner] ?: return
        if (transport.status() !is AdbTransportStatus.Connected) return
        withContext(NonCancellable) {
            withTimeoutOrNull(3.seconds) {
                launchLock.withLock {
                    if (transport.status() is AdbTransportStatus.Connected && transport.clearTarget(owner) is Result.Success) {
                        clearVersions.remove(owner, version)
                    }
                }
            }
        }
    }

    suspend fun displayGeometry(owner: String, policy: DisplayPolicy): Result<HiddenDisplayGeometry, DeviceError> =
        guarded(owner, policy) { gen -> transport.displayGeometry(owner, gen) }

    suspend fun capture(owner: String, policy: DisplayPolicy): Result<HiddenCaptureResult, DeviceError> =
        guarded(owner, policy) { gen -> transport.capture(owner, gen) }

    suspend fun swipe(
        owner: String, policy: DisplayPolicy, operation: String,
        x: Float, y: Float, x2: Float, y2: Float, durationMs: Int, geometry: HiddenDisplayGeometry,
    ): Result<Unit, DeviceError> = guarded(owner, policy) { gen ->
        transport.swipe(owner, operation, x, y, x2, y2, durationMs, geometry, gen)
    }

    suspend fun press(owner: String, policy: DisplayPolicy, action: String): Result<Unit, DeviceError> =
        guarded(owner, policy, checkAfter = action != "back") { gen -> transport.press(owner, action, gen) }

    suspend fun typeText(owner: String, policy: DisplayPolicy, leaseToken: String, leaseDeadline: Long, value: String): Result<Unit, DeviceError> =
        guarded(owner, policy) { gen -> transport.typeText(owner, leaseToken, leaseDeadline, value, gen) }

    suspend fun editorAction(owner: String, policy: DisplayPolicy, leaseToken: String, leaseDeadline: Long): Result<Unit, DeviceError> =
        guarded(owner, policy) { gen -> transport.editorAction(owner, leaseToken, leaseDeadline, gen) }

    suspend fun lookup(owner: String, policy: DisplayPolicy, query: String): Result<List<InstalledApp>, DeviceError> {
        transport.requireConnected().handleFailure { return Result.Failure(it) }
        ensureBound(owner, policy).handleFailure { return Result.Failure(it) }
        return transport.apps(owner, query)
    }

    suspend fun unlockScreen(owner: String, policy: DisplayPolicy, kind: CredentialKind, secret: String): Result<Unit, DeviceError> {
        ensureBound(owner, policy).handleFailure { return Result.Failure(it) }
        return transport.unlockScreen(owner, kind, secret)
    }

    private suspend fun <T> guarded(
        owner: String,
        policy: DisplayPolicy,
        checkAfter: Boolean = true,
        call: suspend (Long?) -> Result<T, DeviceError>,
    ): Result<T, DeviceError> {
        val currentTarget = target(owner)
        checkAvailable(owner, policy).handleFailure { return Result.Failure(it) }
        transport.requireConnected().handleFailure { return Result.Failure(it) }
        val pendingClear = clearVersions[owner]
        if (pendingClear != null) {
            transport.clearTarget(owner).handleFailure { return Result.Failure(it) }
            clearVersions.remove(owner, pendingClear)
        }
        ensureBound(owner, policy).handleFailure { return Result.Failure(it) }
        val result = call((currentTarget as? Target.Hidden)?.generation).getOrElse { return Result.Failure(it) }
        if (checkAfter) checkAvailable(owner, policy).handleFailure { return Result.Failure(it) }
        return Result.Success(result)
    }

    private suspend fun flushClears(): Result<Unit, DeviceError> {
        for ((released, version) in clearVersions.entries.toList()) {
            transport.clearTarget(released).handleFailure { return Result.Failure(it) }
            clearVersions.remove(released, version)
        }
        return Result.Success(Unit)
    }

    private suspend fun ensureBound(owner: String, policy: DisplayPolicy): Result<Unit, DeviceError> = bindLock.withLock {
        val generation = transport.status().generation
        if (boundOwners[owner] != generation) {
            transport.bindOwner(owner, policy).handleFailure { return@withLock Result.Failure(it) }
            if (generation != transport.status().generation) {
                return@withLock Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
            }
            boundOwners[owner] = generation
        }
        Result.Success(Unit)
    }

    private fun finishLaunch(owner: String, pending: Target, previous: Target?, generation: Long, failure: DeviceError?) {
        targets.computeIfPresent(owner) { _, current ->
            when {
                current !== pending -> current
                previous is Target.TakenOver && generation == transport.status().generation -> previous
                failure != null -> Target.Unavailable(failure.code, failure.message)
                else -> pending
            }
        }
    }

    private fun resolveLaunchedTarget(owner: String, connectionGen: Long, targetGen: Long): Target {
        if (!isConnectionActive(connectionGen)) {
            return Target.Unavailable("adb_disconnected", "The hidden display disconnected. Launch the app again.")
        }
        return resolveConnectedTarget(owner, connectionGen, targetGen)
    }

    private fun resolveConnectedTarget(owner: String, connectionGen: Long, targetGen: Long): Target =
        if (isTargetTakenOver(owner, connectionGen, targetGen)) {
            Target.TakenOver(connectionGen, targetGen)
        } else {
            Target.Hidden(connectionGen, targetGen)
        }

    private fun isConnectionActive(generation: Long): Boolean {
        val status = transport.status()
        if (generation != status.generation) return false
        return status is AdbTransportStatus.Connected
    }

    private fun isTargetTakenOver(owner: String, connectionGen: Long, targetGen: Long): Boolean {
        val taken = takenOver[owner] ?: return false
        return matchesTakeover(taken, connectionGen, targetGen)
    }

    private fun matchesTakeover(taken: Pair<Long, Long>, connectionGen: Long, targetGen: Long): Boolean {
        if (taken.first != connectionGen) return false
        return matchesTargetGeneration(taken.second, targetGen)
    }

    private fun matchesTargetGeneration(takenTargetGen: Long, targetGen: Long): Boolean =
        takenTargetGen == targetGen

    private fun recordTakeover(owner: String, connectionGen: Long, targetGen: Long) {
        takenOver.compute(owner) { _, existing -> mergeTakeover(existing, connectionGen, targetGen) }
        targets.computeIfPresent(owner) { _, current ->
            if (current is Target.Hidden && current.connectionGeneration == connectionGen && current.generation == targetGen) {
                Target.TakenOver(connectionGen, targetGen)
            } else current
        }
    }

    private fun mergeTakeover(existing: Pair<Long, Long>?, connectionGen: Long, targetGen: Long): Pair<Long, Long> {
        if (existing == null) return connectionGen to targetGen
        return mergeExistingTakeover(existing, connectionGen, targetGen)
    }

    private fun mergeExistingTakeover(existing: Pair<Long, Long>, connectionGen: Long, targetGen: Long): Pair<Long, Long> {
        if (existing.first != connectionGen) return connectionGen to targetGen
        return newerTakeover(existing, connectionGen, targetGen)
    }

    private fun newerTakeover(existing: Pair<Long, Long>, connectionGen: Long, targetGen: Long): Pair<Long, Long> =
        if (existing.second > targetGen) existing else connectionGen to targetGen

    private fun target(owner: String): Target? {
        val current = targets[owner]
        val taken = takenOver[owner]
        return if (current is Target.Hidden && taken != null && taken.first == current.connectionGeneration && taken.second == current.generation) {
            Target.TakenOver(current.connectionGeneration, current.generation)
        } else current
    }

    private fun takeover() = DeviceError("user_takeover", "The user opened this app. Hidden control has stopped.")
}
