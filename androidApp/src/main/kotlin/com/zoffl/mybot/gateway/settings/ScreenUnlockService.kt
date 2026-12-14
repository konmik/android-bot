package com.zoffl.mybot.gateway.settings


import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.gateway.device.HiddenApps

class ScreenUnlockService(
    private val credentials: ScreenCredentials,
    private val screen: ScreenStatus,
    private val unlock: HiddenApps,
) {
    suspend fun requireUnlocked(owner: String): Result<Unit, DeviceError> = credentials.useCredential { attempt ->
        if (screen.unlocked()) return@useCredential Result.Success(Unit)
        attempt.reserve().handleFailure { return@useCredential Result.Failure(failed()) }
        currentCoroutineContext().ensureActive()
        unlock.unlockScreen(owner, DisplayPolicy.PhysicalAllowed, attempt.kind, attempt.secret).handleFailure { return@useCredential Result.Failure(failed()) }
        currentCoroutineContext().ensureActive()
        if (!screen.unlocked()) return@useCredential Result.Failure(failed())
        attempt.confirm().handleFailure { return@useCredential Result.Failure(failed()) }
        if (!screen.unlocked()) Result.Failure(failed()) else Result.Success(Unit)
    }

    private fun failed() = DeviceError("screen_unlock_failed", "Screen unlock was not confirmed. Replace the screen credential in Settings.")
}
