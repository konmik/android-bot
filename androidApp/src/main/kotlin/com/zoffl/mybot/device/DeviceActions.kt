package com.zoffl.mybot.device

import android.content.ComponentName
import android.content.Intent
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import kotlinx.serialization.json.*

enum class DisplayPolicy { PhysicalAllowed, VirtualOnly }

object DeviceActions {
    fun validate(policy: DisplayPolicy, command: String, args: JsonObject): Result<Unit, DeviceError> {
        fun invalid(message: String) = Result.Failure(DeviceError("invalid_arguments", message))
        fun string(name: String, required: Boolean = false): Result<String?, DeviceError> {
            val value = args[name] ?: return if (required) invalid("$command requires $name") else Result.Success(null)
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return invalid("$name must be a string")
            return Result.Success(text)
        }
        fun flag(name: String): Result<Boolean?, DeviceError> {
            val value = args[name] ?: return Result.Success(null)
            val flag = (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                ?: return invalid("$name must be a boolean")
            return Result.Success(flag)
        }
        fun number(name: String, minimum: Int, maximum: Int): Result<Unit, DeviceError> {
            val value = args[name] ?: return Result.Success(Unit)
            val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return invalid("Invalid $name")
            return if (number in minimum..maximum) Result.Success(Unit) else invalid("Invalid $name")
        }
        if (listOf("ref", "text", "description", "resourceId", "until").any(args::containsKey)) {
            return Result.Failure(DeviceError("disabled", "Selectors are disabled. Use the phone screenshot tool."))
        }
        val hidden = flag("hidden").getOrElse { return Result.Failure(it) }
        if (policy == DisplayPolicy.VirtualOnly && (hidden == false || command == "press" && string("action", true).getOrElse { return Result.Failure(it) } != "back")) {
            return Result.Failure(DeviceError("policy_denied", "This conversation can only control an app on a virtual display."))
        }
        when (command) {
            "intent" -> {
                for (name in listOf("uri", "action", "data", "type", "package", "component")) string(name).handleFailure { return Result.Failure(it) }
                string("component").getOrElse { return Result.Failure(it) }?.let {
                    if (ComponentName.unflattenFromString(it) == null) return invalid("Invalid intent component")
                }
                string("uri").getOrElse { return Result.Failure(it) }?.let {
                    try { Intent.parseUri(it, Intent.URI_INTENT_SCHEME) } catch (_: Exception) { return invalid("Invalid intent URI") }
                }
                args["categories"]?.let { value ->
                    if (value !is JsonArray || value.any { (it as? JsonPrimitive)?.isString != true }) return invalid("categories must contain strings")
                }
                args["extras"]?.let { value ->
                    if (value !is JsonObject || value.values.any { it !is JsonPrimitive }) return invalid("Intent extras must be primitive values")
                }
            }
            "tap", "long-press", "swipe" -> {
                for (name in if (command == "swipe") listOf("x1", "y1", "x2", "y2") else listOf("x", "y")) {
                    val value = (args[name] as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull
                    if (value == null || !value.isFinite() || value < 0) return invalid("Invalid coordinate $name")
                }
                string("screenshotId").handleFailure { return Result.Failure(it) }
                number("durationMs", 1, 5000).handleFailure { return Result.Failure(it) }
            }
            "type" -> string("value", true).handleFailure { return Result.Failure(it) }
            "editor-action" -> if (args.containsKey("action")) return invalid("editor-action invokes the element's current IME action")
            "press" -> if (string("action", true).getOrElse { return Result.Failure(it) } !in setOf("back", "home", "recents", "notifications", "quick-settings")) return invalid("Invalid press action")
            "wait" -> {
                if (flag("idle").getOrElse { return Result.Failure(it) } != true) return Result.Failure(DeviceError("disabled", "Only idle waits are available"))
                number("quietMs", 50, 10000).handleFailure { return Result.Failure(it) }
            }
            "screenshot" -> Unit
            else -> return Result.Failure(DeviceError("unknown_command", "Unknown device command $command"))
        }
        return Result.Success(Unit)
    }
}
