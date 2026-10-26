package com.zoffl.mybot.device

import android.content.ComponentName
import android.content.Intent
import kotlinx.serialization.json.*

enum class DisplayPolicy { PhysicalAllowed, VirtualOnly }

internal object DeviceActions {
    fun validate(policy: DisplayPolicy, command: String, args: JsonObject) {
        fun invalid(message: String): Nothing = throw DeviceFailure("invalid_arguments", message)
        fun string(name: String, required: Boolean = false): String? {
            val value = args[name] ?: if (required) invalid("$command requires $name") else return null
            return (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid("$name must be a string")
        }
        fun flag(name: String): Boolean? {
            val value = args[name] ?: return null
            return (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: invalid("$name must be a boolean")
        }
        fun number(name: String, minimum: Int, maximum: Int) {
            val value = args[name] ?: return
            val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid("Invalid $name")
            if (number !in minimum..maximum) invalid("Invalid $name")
        }
        if (listOf("ref", "text", "description", "resourceId", "until").any(args::containsKey)) {
            throw DeviceFailure("disabled", "Selectors are disabled. Use the phone screenshot tool.")
        }
        if (policy == DisplayPolicy.VirtualOnly && (flag("hidden") == false || command == "press" && string("action", true) != "back")) {
            throw DeviceFailure("policy_denied", "This conversation can only control an app on a virtual display.")
        }
        when (command) {
            "intent" -> {
                flag("hidden")
                for (name in listOf("uri", "action", "data", "type", "package", "component")) string(name)
                string("component")?.let { if (ComponentName.unflattenFromString(it) == null) invalid("Invalid intent component") }
                string("uri")?.let { try { Intent.parseUri(it, Intent.URI_INTENT_SCHEME) } catch (_: Exception) { invalid("Invalid intent URI") } }
                args["categories"]?.let { value ->
                    if (value !is JsonArray || value.any { (it as? JsonPrimitive)?.isString != true }) invalid("categories must contain strings")
                }
                args["extras"]?.let { value ->
                    if (value !is JsonObject || value.values.any { it !is JsonPrimitive }) invalid("Intent extras must be primitive values")
                }
            }
            "tap", "long-press", "swipe" -> {
                for (name in if (command == "swipe") listOf("x1", "y1", "x2", "y2") else listOf("x", "y")) {
                    val value = (args[name] as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull
                    if (value == null || !value.isFinite() || value < 0) invalid("Invalid coordinate $name")
                }
                string("screenshotId")
                number("durationMs", 1, 5000)
            }
            "type" -> string("value", true)
            "editor-action" -> if (args.containsKey("action")) invalid("editor-action invokes the element's current IME action")
            "press" -> if (string("action", true) !in setOf("back", "home", "recents", "notifications", "quick-settings")) invalid("Invalid press action")
            "wait" -> {
                if (flag("idle") != true) throw DeviceFailure("disabled", "Only idle waits are available")
                number("quietMs", 50, 10000)
            }
            "screenshot" -> Unit
            else -> throw DeviceFailure("unknown_command", "Unknown device command $command")
        }
    }
}
