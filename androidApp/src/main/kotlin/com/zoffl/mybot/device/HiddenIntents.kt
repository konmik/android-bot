package com.zoffl.mybot.device

import android.content.Context
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import org.json.JSONObject

object HiddenIntents {
    fun parse(context: Context, args: JSONObject): Result<Intent, DeviceError> {
        if (args.has("uri")) return captureResult({ error -> DeviceError("invalid_arguments", error.message ?: "Invalid intent URI.") }) { Intent.parseUri(args.getString("uri"), Intent.URI_INTENT_SCHEME) }
        val packageName = args.optString("package", null)
        if (packageName != null && !args.has("action") && !args.has("data") && !args.has("component")) {
            val launcher = context.packageManager.getLaunchIntentForPackage(packageName) ?: return Result.Failure(DeviceError("invalid_arguments", "The app has no launcher activity."))
            addExtras(launcher, args.optJSONObject("extras")).handleFailure { return Result.Failure(it) }
            return Result.Success(launcher)
        }
        val intent = Intent(args.optString("action", Intent.ACTION_VIEW))
        val data = if (args.has("data")) Uri.parse(args.getString("data")) else null
        if (args.has("type")) intent.setDataAndType(data, args.getString("type"))
        else intent.data = data
        if (packageName != null) intent.setPackage(packageName)
        if (args.has("component")) {
            val component = ComponentName.unflattenFromString(args.getString("component")) ?: return Result.Failure(DeviceError("invalid_arguments", "Invalid intent component."))
            intent.component = component
        }
        val categories = args.optJSONArray("categories")
        if (args.has("categories") && categories == null) return Result.Failure(DeviceError("invalid_arguments", "categories must be an array."))
        if (categories != null) for (i in 0 until categories.length()) intent.addCategory(categories.getString(i))
        if (args.has("extras") && args.optJSONObject("extras") == null) return Result.Failure(DeviceError("invalid_arguments", "extras must be an object."))
        addExtras(intent, args.optJSONObject("extras")).handleFailure { return Result.Failure(it) }
        return Result.Success(intent)
    }

    private fun addExtras(intent: Intent, extras: JSONObject?): Result<Unit, DeviceError> {
        if (extras == null) return Result.Success(Unit)
        val keys = extras.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            when (val value = extras.get(key)) {
                JSONObject.NULL -> intent.putExtra(key, null as String?)
                is String -> intent.putExtra(key, value)
                is Boolean -> intent.putExtra(key, value)
                is Int -> intent.putExtra(key, value)
                is Long -> intent.putExtra(key, value)
                is Number -> intent.putExtra(key, value.toDouble())
                else -> return Result.Failure(DeviceError("invalid_arguments", "Intent extras must be primitive values."))
            }
        }
        return Result.Success(Unit)
    }

}
