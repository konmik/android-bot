package com.zoffl.android.bot.service.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenGestureCanceller
import com.zoffl.android.bot.gateway.device.HiddenOwnerDisplay
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import kotlinx.coroutines.withContext

class HiddenInputController(
    private val displays: HiddenDisplaySession,
    private val shell: HiddenShell,
    private val gestureCanceller: HiddenGestureCanceller,
    private val dispatchers: AppDispatchers,
) {
    private data class OwnershipTarget(
        val owner: String,
        val expectedGeneration: Long?,
        val virtualOnly: Boolean,
    )

    suspend fun swipe(
        owner: String,
        expectedGeneration: Long?,
        virtualOnly: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Int,
    ): Result<Unit, DeviceError> {
        val target = OwnershipTarget(owner, expectedGeneration, virtualOnly)
        return runGuardedInput(target, expectedGeometry, allowMissingTask = false) { display ->
            performSwipe(target, display, startX, startY, endX, endY, durationMs)
        }
    }

    suspend fun press(
        owner: String,
        expectedGeneration: Long?,
        virtualOnly: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        action: String,
    ): Result<Unit, DeviceError> {
        val target = OwnershipTarget(owner, expectedGeneration, virtualOnly)
        return runGuardedInput(target, expectedGeometry, allowMissingTask = action == "back") { display ->
            performPress(display, action)
        }
    }

    private suspend fun runGuardedInput(
        target: OwnershipTarget,
        expectedGeometry: HiddenDisplayGeometry?,
        allowMissingTask: Boolean,
        action: suspend (HiddenOwnerDisplay) -> Result<Unit, DeviceError>,
    ): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        val display = displays.resolveDisplayForInput(
            target.owner,
            target.expectedGeneration,
            target.virtualOnly,
            expectedGeometry,
            isTextInput = false,
        ).getOrElse { return@withContext Result.Failure(it) }
        action(display).handleFailure { return@withContext Result.Failure(it) }
        verifyOwnershipAfterAction(target, display, allowMissingTask)
    }

    private suspend fun verifyOwnershipAfterAction(
        target: OwnershipTarget,
        display: HiddenOwnerDisplay,
        allowMissingTask: Boolean,
    ): Result<Unit, DeviceError> {
        if (!display.isVirtual || allowMissingTask) return Result.Success(Unit)
        return displays.verifyDisplayOwnership(target.owner, target.expectedGeneration, target.virtualOnly)
    }

    private suspend fun performSwipe(
        target: OwnershipTarget,
        display: HiddenOwnerDisplay,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Int,
    ): Result<Unit, DeviceError> {
        if (!isSwipeInBounds(startX, startY, endX, endY, display.geometry)) {
            return Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
        }
        if (display.isVirtual) {
            displays.verifyDisplayOwnership(target.owner, target.expectedGeneration, target.virtualOnly)
                .handleFailure { return Result.Failure(it) }
        }
        val performed = shell.run(
            "input", "-d", display.displayId.toString(), "swipe",
            startX.toString(), startY.toString(), endX.toString(), endY.toString(), durationMs.toString(),
        )
        return finishSwipe(display.displayId, endX, endY, performed)
    }

    private suspend fun finishSwipe(
        displayId: Int,
        endX: Float,
        endY: Float,
        performed: Result<String, DeviceError>,
    ): Result<Unit, DeviceError> {
        if (performed is Result.Failure) {
            gestureCanceller.cancelGesture(displayId, endX, endY).handleFailure { }
            return performed
        }
        return Result.Success(Unit)
    }

    private fun isSwipeInBounds(startX: Float, startY: Float, endX: Float, endY: Float, geometry: HiddenDisplayGeometry): Boolean =
        isPointInBounds(startX, startY, geometry) && isPointInBounds(endX, endY, geometry)

    private fun isPointInBounds(x: Float, y: Float, geometry: HiddenDisplayGeometry): Boolean =
        isCoordInRange(x, geometry.screenWidth) && isCoordInRange(y, geometry.screenHeight)

    private fun isCoordInRange(value: Float, limit: Int): Boolean =
        value.isFinite() && (value >= 0f) && (value < limit)

    private suspend fun performPress(display: HiddenOwnerDisplay, action: String): Result<Unit, DeviceError> {
        if ((display.displayId != 0) and (action != "back")) {
            return Result.Failure(DeviceError("unsupported_action", "unsupported_action"))
        }
        val statusBarCommand = STATUS_BAR_COMMANDS[action]
        if (statusBarCommand != null) return shell.run("cmd", "statusbar", statusBarCommand).map {}
        val key = KEYEVENT_CODES[action]
            ?: return Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
        return shell.run("input", "-d", display.displayId.toString(), "keyevent", key).map {}
    }

    private companion object {
        val STATUS_BAR_COMMANDS = mapOf(
            "notifications" to "expand-notifications",
            "quick-settings" to "expand-settings",
        )
        val KEYEVENT_CODES = mapOf(
            "back" to "4",
            "home" to "3",
            "recents" to "187",
        )
    }
}
