package com.zoffl.android.bot.gateway.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.handleFailure

object HiddenIntents {
    fun build(context: Context, spec: IntentLaunchSpec): Result<Intent, DeviceError> =
        captureResult({ error -> DeviceError("invalid_arguments", error.message ?: "Invalid intent arguments.") }) {
            buildIntent(context, spec)
        }.flatMap { it }

    private fun buildIntent(context: Context, spec: IntentLaunchSpec): Result<Intent, DeviceError> {
        if (spec.uri != null) return Result.Success(Intent.parseUri(spec.uri, Intent.URI_INTENT_SCHEME))
        val pkg = spec.packageName
        if (pkg != null && isLauncherOnly(spec)) return buildLauncherIntent(context, pkg, spec.extras)
        return buildExplicitIntent(spec)
    }

    private fun isLauncherOnly(spec: IntentLaunchSpec): Boolean =
        spec.action == null && spec.data == null && spec.component == null

    private fun buildLauncherIntent(
        context: Context,
        packageName: String,
        extras: Map<String, IntentExtraValue>,
    ): Result<Intent, DeviceError> {
        val launcher = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: return Result.Failure(DeviceError("invalid_arguments", "The app has no launcher activity."))
        addExtras(launcher, extras)
        return Result.Success(launcher)
    }

    private fun buildExplicitIntent(spec: IntentLaunchSpec): Result<Intent, DeviceError> {
        val intent = Intent(spec.action ?: Intent.ACTION_VIEW)
        applyDataAndType(intent, spec.data, spec.type)
        spec.packageName?.let(intent::setPackage)
        applyComponent(intent, spec.component).handleFailure { return Result.Failure(it) }
        addCategoriesAndExtras(intent, spec)
        return Result.Success(intent)
    }

    private fun applyDataAndType(intent: Intent, rawData: String?, type: String?) {
        val data = rawData?.let(Uri::parse)
        if (type != null) intent.setDataAndType(data, type) else intent.data = data
    }

    private fun applyComponent(intent: Intent, component: String?): Result<Unit, DeviceError> {
        if (component == null) return Result.Success(Unit)
        val parsed = ComponentName.unflattenFromString(component)
            ?: return Result.Failure(DeviceError("invalid_arguments", "Invalid intent component."))
        intent.component = parsed
        return Result.Success(Unit)
    }

    private fun addCategoriesAndExtras(intent: Intent, spec: IntentLaunchSpec) {
        spec.categories.forEach(intent::addCategory)
        addExtras(intent, spec.extras)
    }

    private fun addExtras(intent: Intent, extras: Map<String, IntentExtraValue>) {
        extras.forEach { (key, value) -> putExtra(intent, key, value) }
    }

    private fun putExtra(intent: Intent, key: String, value: IntentExtraValue) {
        when (value) {
            IntentExtraValue.NullValue -> intent.putExtra(key, null as String?)
            is IntentExtraValue.Text -> intent.putExtra(key, value.value)
            is IntentExtraValue.Flag -> intent.putExtra(key, value.value)
            else -> putNumericExtra(intent, key, value)
        }
    }

    private fun putNumericExtra(intent: Intent, key: String, value: IntentExtraValue) {
        when (value) {
            is IntentExtraValue.IntValue -> intent.putExtra(key, value.value)
            is IntentExtraValue.LongValue -> intent.putExtra(key, value.value)
            is IntentExtraValue.DoubleValue -> intent.putExtra(key, value.value)
            else -> Unit
        }
    }
}
