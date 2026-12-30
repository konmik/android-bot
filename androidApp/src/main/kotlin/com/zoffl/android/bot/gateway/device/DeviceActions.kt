package com.zoffl.android.bot.gateway.device

import android.content.ComponentName
import android.content.Intent
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult

object DeviceActions {
    fun validateIntent(spec: IntentLaunchSpec): Result<Unit, DeviceError> {
        spec.component?.let {
            if (ComponentName.unflattenFromString(it) == null) return Result.Failure(DeviceError("invalid_arguments", "Invalid intent component"))
        }
        spec.uri?.let { uri ->
            val parsed = captureResult({ DeviceError("invalid_arguments", "Invalid intent URI") }) { Intent.parseUri(uri, Intent.URI_INTENT_SCHEME) }
            if (parsed is Result.Failure) return parsed
        }
        return Result.Success(Unit)
    }

    fun validatePress(policy: DisplayPolicy, action: String): Result<Unit, DeviceError> {
        if (policy == DisplayPolicy.VirtualOnly && action != "back") {
            return Result.Failure(DeviceError("policy_denied", "This conversation can only control an app on a virtual display."))
        }
        return if (action in setOf("back", "home", "recents", "notifications", "quick-settings")) Result.Success(Unit)
        else Result.Failure(DeviceError("invalid_arguments", "Invalid press action"))
    }
}
