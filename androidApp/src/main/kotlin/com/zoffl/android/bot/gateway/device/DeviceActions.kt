package com.zoffl.android.bot.gateway.device

import android.content.ComponentName
import android.content.Intent
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult

enum class DisplayPolicy { PhysicalAllowed, VirtualOnly }

sealed interface IntentExtraValue {
    data object NullValue : IntentExtraValue
    data class Text(val value: String) : IntentExtraValue
    data class Flag(val value: Boolean) : IntentExtraValue
    data class IntValue(val value: Int) : IntentExtraValue
    data class LongValue(val value: Long) : IntentExtraValue
    data class DoubleValue(val value: Double) : IntentExtraValue
}

data class IntentLaunchSpec(
    val uri: String? = null, val action: String? = null, val data: String? = null, val type: String? = null,
    val packageName: String? = null, val component: String? = null,
    val categories: List<String> = emptyList(), val extras: Map<String, IntentExtraValue> = emptyMap(),
)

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
