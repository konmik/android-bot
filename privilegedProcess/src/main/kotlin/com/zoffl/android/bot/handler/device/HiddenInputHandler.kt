package com.zoffl.android.bot.handler.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDeviceInputGateway
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenOwnerDisplay
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure

class HiddenInputHandler(
    private val displays: HiddenDisplaySession,
    private val inputGateway: HiddenDeviceInputGateway,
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
        val display = resolveDisplay(target, expectedGeometry).getOrElse { return Result.Failure(it) }
        performSwipe(target, display, startX, startY, endX, endY, durationMs).handleFailure { return Result.Failure(it) }
        return verifyVirtualOwnership(target, display)
    }

    suspend fun press(
        owner: String,
        expectedGeneration: Long?,
        virtualOnly: Boolean,
        expectedGeometry: HiddenDisplayGeometry?,
        action: String,
    ): Result<Unit, DeviceError> {
        val target = OwnershipTarget(owner, expectedGeneration, virtualOnly)
        val display = resolveDisplay(target, expectedGeometry).getOrElse { return Result.Failure(it) }
        if ((display.displayId != 0) and (action != "back")) {
            return Result.Failure(DeviceError("unsupported_action", "unsupported_action"))
        }
        inputGateway.press(display.displayId, action).handleFailure { return Result.Failure(it) }
        return if (action == "back") Result.Success(Unit) else verifyVirtualOwnership(target, display)
    }

    private suspend fun resolveDisplay(
        target: OwnershipTarget,
        expectedGeometry: HiddenDisplayGeometry?,
    ): Result<HiddenOwnerDisplay, DeviceError> = displays.resolveDisplayForInput(
        target.owner,
        target.expectedGeneration,
        target.virtualOnly,
        expectedGeometry,
    )

    private suspend fun performSwipe(
        target: OwnershipTarget,
        display: HiddenOwnerDisplay,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Int,
    ): Result<Unit, DeviceError> {
        if (!(isPointInBounds(startX, startY, display.geometry) and isPointInBounds(endX, endY, display.geometry))) {
            return Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
        }
        verifyVirtualOwnership(target, display).handleFailure { return Result.Failure(it) }
        return inputGateway.swipe(display.displayId, startX, startY, endX, endY, durationMs)
    }

    private suspend fun verifyVirtualOwnership(
        target: OwnershipTarget,
        display: HiddenOwnerDisplay,
    ): Result<Unit, DeviceError> =
        if (!display.isVirtual) Result.Success(Unit)
        else displays.verifyDisplayOwnership(target.owner, target.expectedGeneration, target.virtualOnly)

    private fun isPointInBounds(x: Float, y: Float, geometry: HiddenDisplayGeometry): Boolean =
        isCoordInRange(x, geometry.screenWidth) and isCoordInRange(y, geometry.screenHeight)

    private fun isCoordInRange(value: Float, limit: Int): Boolean =
        value.isFinite() and (value >= 0f) and (value < limit)
}
