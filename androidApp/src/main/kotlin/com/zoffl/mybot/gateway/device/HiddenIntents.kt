package com.zoffl.mybot.gateway.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult

object HiddenIntents {
    fun build(context: Context, spec: IntentLaunchSpec): Result<Intent, DeviceError> =
        captureResult({ error -> DeviceError("invalid_arguments", error.message ?: "Invalid intent arguments.") }) {
            if (spec.uri != null) return@captureResult Intent.parseUri(spec.uri, Intent.URI_INTENT_SCHEME)
            if (spec.packageName != null && spec.action == null && spec.data == null && spec.component == null) {
                val launcher = context.packageManager.getLaunchIntentForPackage(spec.packageName)
                    ?: return Result.Failure(DeviceError("invalid_arguments", "The app has no launcher activity."))
                return@captureResult launcher.apply { addExtras(this, spec.extras) }
            }
            val intent = Intent(spec.action ?: Intent.ACTION_VIEW)
            val data = spec.data?.let(Uri::parse)
            if (spec.type != null) intent.setDataAndType(data, spec.type) else intent.data = data
            spec.packageName?.let(intent::setPackage)
            spec.component?.let {
                intent.component = ComponentName.unflattenFromString(it)
                    ?: return Result.Failure(DeviceError("invalid_arguments", "Invalid intent component."))
            }
            spec.categories.forEach(intent::addCategory)
            addExtras(intent, spec.extras)
            intent
        }

    private fun addExtras(intent: Intent, extras: Map<String, IntentExtraValue>) {
        extras.forEach { (key, value) ->
            when (value) {
                IntentExtraValue.NullValue -> intent.putExtra(key, null as String?)
                is IntentExtraValue.Text -> intent.putExtra(key, value.value)
                is IntentExtraValue.Flag -> intent.putExtra(key, value.value)
                is IntentExtraValue.IntValue -> intent.putExtra(key, value.value)
                is IntentExtraValue.LongValue -> intent.putExtra(key, value.value)
                is IntentExtraValue.DoubleValue -> intent.putExtra(key, value.value)
            }
        }
    }
}
