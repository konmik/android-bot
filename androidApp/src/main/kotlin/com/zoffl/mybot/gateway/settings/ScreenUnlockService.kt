package com.zoffl.mybot.gateway.settings

import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class ScreenUnlockService(
    private val credentials: ScreenCredentials,
    private val screen: ScreenStatus,
    private val unlock: HiddenApps,
) {
    suspend fun requireUnlocked(owner: String): Result<Unit, DeviceError> {
        if (screen.unlocked()) {
            credentials.requireReady().handleFailure { return Result.Failure(it) }
            if (screen.unlocked()) return Result.Success(Unit)
        }
        val reserved = credentials.reserveUnlock().getOrElse { return Result.Failure(it) }
        try {
            reserved.use { draft ->
                if (!screen.unlocked()) {
                    currentCoroutineContext().ensureActive()
                    val secret = draft.copyCharacters()
                    try {
                        unlock.unlockScreen(owner, DisplayPolicy.PhysicalAllowed, draft.kind, secret)
                            .handleFailure { return Result.Failure(failed()) }
                    } finally {
                        secret.fill('\u0000')
                    }
                    currentCoroutineContext().ensureActive()
                    if (!screen.unlocked()) return Result.Failure(failed())
                }
            }
            credentials.confirmUnlock().handleFailure { return Result.Failure(failed()) }
            return if (!screen.unlocked()) Result.Failure(failed()) else Result.Success(Unit)
        } finally {
            credentials.finishUnlock()
        }
    }

    private fun failed() = DeviceError("screen_unlock_failed", "Screen unlock was not confirmed. Replace the screen credential in Settings.")
}
