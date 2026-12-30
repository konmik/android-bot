package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result

sealed interface HiddenAppTarget {
    data class Hidden(val generation: Long) : HiddenAppTarget
    data class TakenOver(val generation: Long) : HiddenAppTarget
    data class Unavailable(val code: String, val message: String) : HiddenAppTarget
}

data class HiddenAppOwnerState(
    val target: HiddenAppTarget? = null,
    val takenOverGeneration: Long? = null,
    val boundPolicy: DisplayPolicy? = null,
    val clearVersion: Long? = null,
    val ownerEpoch: Long = 0L,
)

fun launchOutcomeForTarget(
    accepted: HiddenAppTarget,
    launched: HiddenDisplayLaunch,
): Result<LaunchResult, DeviceError> = when (accepted) {
    is HiddenAppTarget.Hidden -> Result.Success(LaunchResult(true, launched.geometry.displayId, launched.taskId))
    is HiddenAppTarget.TakenOver -> Result.Failure(hiddenTakeoverError())
    is HiddenAppTarget.Unavailable -> Result.Failure(DeviceError(accepted.code, accepted.message))
}

fun nextVisibleLaunchOwnerState(
    current: HiddenAppOwnerState,
    capturedEpoch: Long,
    capturedClearVersion: Long?,
): HiddenAppOwnerState {
    val nextClear = if (current.clearVersion == capturedClearVersion) null else current.clearVersion
    return if (current.ownerEpoch != capturedEpoch) {
        current.copy(clearVersion = nextClear)
    } else {
        current.copy(target = null, takenOverGeneration = null, clearVersion = nextClear)
    }
}

fun isIdleHiddenOwner(state: HiddenAppOwnerState): Boolean =
    state == HiddenAppOwnerState(ownerEpoch = state.ownerEpoch)

fun isStalePendingLaunch(current: HiddenAppOwnerState, launchEpoch: Long, pending: HiddenAppTarget): Boolean =
    current.ownerEpoch != launchEpoch || current.target !== pending

fun resolveUnfinishedLaunch(
    previous: HiddenAppTarget?,
    failure: DeviceError?,
    pending: HiddenAppTarget,
): HiddenAppTarget = when {
    previous is HiddenAppTarget.TakenOver -> previous
    failure != null -> HiddenAppTarget.Unavailable(failure.code, failure.message)
    else -> pending
}

fun takeoverTarget(current: HiddenAppTarget?, targetGen: Long): HiddenAppTarget? {
    if (current !is HiddenAppTarget.Hidden) return current
    return if (current.generation == targetGen) HiddenAppTarget.TakenOver(targetGen) else current
}

fun mergeTakeover(existing: Long?, targetGen: Long): Long =
    maxOf(existing ?: targetGen, targetGen)

fun effectiveTarget(state: HiddenAppOwnerState?): HiddenAppTarget? {
    val current = state?.target ?: return null
    return resolveEffectiveTarget(current, state.takenOverGeneration)
}

private fun resolveEffectiveTarget(current: HiddenAppTarget, takenOverGeneration: Long?): HiddenAppTarget =
    if (current is HiddenAppTarget.Hidden) effectiveHiddenTarget(current, takenOverGeneration) else current

private fun effectiveHiddenTarget(current: HiddenAppTarget.Hidden, takenOverGeneration: Long?): HiddenAppTarget {
    val takenOver = takenOverGeneration ?: return current
    return resolveTakenOverHiddenTarget(current, takenOver)
}

private fun resolveTakenOverHiddenTarget(current: HiddenAppTarget.Hidden, takenOver: Long): HiddenAppTarget =
    if (takenOver == current.generation) HiddenAppTarget.TakenOver(current.generation) else current

fun hiddenTakeoverError(): DeviceError =
    DeviceError("user_takeover", "The user opened this app. Hidden control has stopped.")
