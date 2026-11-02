package com.zoffl.mybot.gateway.settings

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.gateway.device.HiddenApps

class ScreenUnlockService(
    private val credentials: ScreenCredentials,
    private val screenUnlocked: () -> Boolean,
    private val unlock: HiddenApps,
) {
    suspend fun requireUnlocked(owner: String): Result<Unit, DeviceError> = credentials.useCredential { attempt ->
        if (screenUnlocked()) return@useCredential Result.Success(Unit)
        attempt.reserve().handleFailure { return@useCredential Result.Failure(failed()) }
        currentCoroutineContext().ensureActive()
        unlock.unlockScreen(owner, attempt.kind, attempt.secret).handleFailure { return@useCredential Result.Failure(failed()) }
        currentCoroutineContext().ensureActive()
        if (!screenUnlocked()) return@useCredential Result.Failure(failed())
        attempt.confirm().handleFailure { return@useCredential Result.Failure(failed()) }
        if (!screenUnlocked()) Result.Failure(failed()) else Result.Success(Unit)
    }

    private fun failed() = DeviceError("screen_unlock_failed", "Screen unlock was not confirmed. Replace the screen credential in Settings.")
}

fun screenUnlocked(context: Context): Boolean {
    val keyguard = context.getSystemService(KeyguardManager::class.java)
    return context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON &&
        !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
}
