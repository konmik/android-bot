package com.zoffl.mybot.device

import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import org.json.JSONObject

internal object HiddenIntents {
    fun parse(context: Context, args: JSONObject): Intent {
        if (args.has("uri")) return Intent.parseUri(args.getString("uri"), Intent.URI_INTENT_SCHEME)
        val packageName = args.optString("package", null)
        if (packageName != null && !args.has("action") && !args.has("data") && !args.has("component")) {
            val launcher = context.packageManager.getLaunchIntentForPackage(packageName) ?: throw IllegalArgumentException("The app has no launcher activity.")
            addExtras(launcher, args.optJSONObject("extras"))
            return launcher
        }
        val intent = Intent(args.optString("action", Intent.ACTION_VIEW))
        val data = if (args.has("data")) Uri.parse(args.getString("data")) else null
        if (args.has("type")) intent.setDataAndType(data, args.getString("type"))
        else intent.data = data
        if (packageName != null) intent.setPackage(packageName)
        if (args.has("component")) {
            val component = ComponentName.unflattenFromString(args.getString("component")) ?: throw IllegalArgumentException("Invalid intent component.")
            intent.component = component
        }
        val categories = args.optJSONArray("categories")
        if (args.has("categories") && categories == null) throw IllegalArgumentException("categories must be an array.")
        if (categories != null) for (i in 0 until categories.length()) intent.addCategory(categories.getString(i))
        if (args.has("extras") && args.optJSONObject("extras") == null) throw IllegalArgumentException("extras must be an object.")
        addExtras(intent, args.optJSONObject("extras"))
        return intent
    }

    private fun addExtras(intent: Intent, extras: JSONObject?) {
        if (extras == null) return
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
                else -> throw IllegalArgumentException("Intent extras must be primitive values.")
            }
        }
    }

}
