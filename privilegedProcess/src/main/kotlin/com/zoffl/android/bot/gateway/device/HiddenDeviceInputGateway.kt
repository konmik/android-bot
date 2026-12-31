package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class HiddenDeviceInputGateway(
    private val shell: HiddenShell,
    private val gestureCanceller: HiddenGestureCanceller,
) {
    suspend fun swipe(
        displayId: Int,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Int,
    ): Result<Unit, DeviceError> {
        var succeeded = false
        return try {
            val result = shell.run(
                "input", "-d", displayId.toString(), "swipe",
                startX.toString(), startY.toString(), endX.toString(), endY.toString(), durationMs.toString(),
            ).map {}
            succeeded = result is Result.Success
            result
        } finally {
            if (!succeeded) {
                withContext(NonCancellable) {
                    gestureCanceller.cancelGesture(displayId, endX, endY).handleFailure { }
                }
            }
        }
    }

    suspend fun press(displayId: Int, action: String): Result<Unit, DeviceError> {
        val statusBarCommand = STATUS_BAR_COMMANDS[action]
        if (statusBarCommand != null) return shell.run("cmd", "statusbar", statusBarCommand).map {}
        val key = KEYEVENT_CODES[action]
            ?: return Result.Failure(DeviceError("invalid_arguments", "invalid_arguments"))
        return shell.run("input", "-d", displayId.toString(), "keyevent", key).map {}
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
