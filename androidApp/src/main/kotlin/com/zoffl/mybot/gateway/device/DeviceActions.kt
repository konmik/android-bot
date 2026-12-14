package com.zoffl.mybot.gateway.device

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.serialization.json.*

enum class DisplayPolicy { PhysicalAllowed, VirtualOnly }

object DeviceActions {
    fun validate(policy: DisplayPolicy, command: String, args: JsonObject): Result<DeviceAction, DeviceError> {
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
        val action = DeviceAction.entries.firstOrNull { it.command == command }
            ?: return Result.Failure(DeviceError("unknown_command", "Unknown device command $command"))
        when (action) {
            DeviceAction.Intent -> {
                val uri = string("uri").getOrElse { return Result.Failure(it) }
                for (name in listOf("action", "data", "type", "package")) string(name).handleFailure { return Result.Failure(it) }
                val component = string("component").getOrElse { return Result.Failure(it) }
                component?.let {
                    if (ComponentName.unflattenFromString(it) == null) return invalid("Invalid intent component")
                }
                uri?.let {
                    try { Intent.parseUri(it, Intent.URI_INTENT_SCHEME) } catch (_: Exception) { return invalid("Invalid intent URI") }
                }
                args["categories"]?.let { value ->
                    if (value !is JsonArray || value.any { (it as? JsonPrimitive)?.isString != true }) return invalid("categories must contain strings")
                }
                args["extras"]?.let { value ->
                    if (value !is JsonObject || value.values.any { it !is JsonPrimitive }) return invalid("Intent extras must be primitive values")
                }
            }
            DeviceAction.Tap, DeviceAction.LongPress, DeviceAction.Swipe -> {
                for (name in if (command == "swipe") listOf("x1", "y1", "x2", "y2") else listOf("x", "y")) {
                    val value = (args[name] as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull
                    if (value == null || !value.isFinite() || value < 0) return invalid("Invalid coordinate $name")
                }
                string("screenshotId").handleFailure { return Result.Failure(it) }
                number("durationMs", 1, 5000).handleFailure { return Result.Failure(it) }
            }
            DeviceAction.Type -> string("value", true).handleFailure { return Result.Failure(it) }
            DeviceAction.EditorAction -> if (args.containsKey("action")) return invalid("editor-action invokes the element's current IME action")
            DeviceAction.Press -> if (string("action", true).getOrElse { return Result.Failure(it) } !in setOf("back", "home", "recents", "notifications", "quick-settings")) return invalid("Invalid press action")
            DeviceAction.Wait -> {
                if (flag("idle").getOrElse { return Result.Failure(it) } != true) return Result.Failure(DeviceError("disabled", "Only idle waits are available"))
                number("quietMs", 50, 10000).handleFailure { return Result.Failure(it) }
            }
            DeviceAction.Screenshot -> Unit
        }
        return Result.Success(action)
    }

    fun validateScheduledIntent(spec: JsonObject): Result<Unit, DeviceError> {
        parseIntent(spec).map {}.getOrElse { return Result.Failure(it) }
        val mode = spec.text("mode").getOrElse { return Result.Failure(it) } ?: "activity"
        if (mode != "activity") return Result.Failure(DeviceError("policy_denied", "Scheduled intents must launch an activity on a virtual display."))
        return validate(DisplayPolicy.VirtualOnly, "intent", spec).map { }
    }

    fun parseIntent(spec: JsonObject): Result<Intent, DeviceError> {
        fun invalid(message: String) = Result.Failure(DeviceError("invalid_arguments", message))
        return captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid intent arguments.") }) {
            val mode = spec.text("mode").getOrElse { return Result.Failure(it) } ?: "activity"
            if (mode !in setOf("activity", "broadcast", "service")) return invalid("Invalid intent mode.")
            val uri = spec.text("uri").getOrElse { return Result.Failure(it) }
            if (uri != null) return@captureResult Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
            val intent = Intent()
            intent.action = spec.text("action").getOrElse { return Result.Failure(it) } ?: Intent.ACTION_VIEW
            val data = spec.text("data").getOrElse { return Result.Failure(it) }?.let(Uri::parse)
            val type = spec.text("type").getOrElse { return Result.Failure(it) }
            if (type == null) intent.data = data else intent.setDataAndType(data, type)
            spec.text("package").getOrElse { return Result.Failure(it) }?.let { intent.setPackage(it) }
            spec.text("component").getOrElse { return Result.Failure(it) }?.let {
                intent.component = ComponentName.unflattenFromString(it) ?: return invalid("Invalid intent component.")
            }
            spec["categories"]?.let { categories -> categories.jsonArray.forEach { intent.addCategory(it.jsonPrimitive.content) } }
            spec["extras"]?.let { extras ->
                extras.jsonObject.forEach { (key, value) ->
                    val primitive = value as? JsonPrimitive ?: return invalid("Intent extras must be primitive values.")
                    when {
                        primitive == JsonNull -> intent.putExtra(key, null as String?)
                        primitive.isString -> intent.putExtra(key, primitive.content)
                        primitive.booleanOrNull != null -> intent.putExtra(key, primitive.boolean)
                        primitive.intOrNull != null -> intent.putExtra(key, primitive.int)
                        primitive.longOrNull != null -> intent.putExtra(key, primitive.long)
                        primitive.doubleOrNull != null -> intent.putExtra(key, primitive.double)
                        else -> return invalid("Invalid intent extra.")
                    }
                }
            }
            intent
        }
    }

    private fun JsonObject.text(name: String): Result<String?, DeviceError> {
        val value = this[name] ?: return Result.Success(null)
        if (value !is JsonPrimitive || !value.isString) return Result.Failure(DeviceError("invalid_arguments", "$name must be a string."))
        return Result.Success(value.content)
    }
}
