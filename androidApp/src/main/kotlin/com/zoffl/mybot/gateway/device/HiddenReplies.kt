package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.result.Result
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

fun validateHiddenLaunchReply(reply: JsonObject): Result<Long, DeviceError> {
    val displayId = (reply["displayId"] as? JsonPrimitive)?.intOrNull
        ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not return a hidden display."))
    if ((reply["taskId"] as? JsonPrimitive)?.intOrNull == null) return Result.Failure(DeviceError("hidden_launch_failed", "Android did not return an app task."))
    if (displayId <= 0) return Result.Failure(DeviceError("hidden_launch_failed", "Android did not create a hidden display."))
    val generation = (reply["generation"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
        ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not return a hidden display generation."))
    return Result.Success(generation)
}

fun validateScreenUnlockReply(reply: JsonObject): Result<Unit, DeviceError> {
    if ((reply["unlocked"] as? JsonPrimitive)?.contentOrNull != "true") return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
    return Result.Success(Unit)
}
