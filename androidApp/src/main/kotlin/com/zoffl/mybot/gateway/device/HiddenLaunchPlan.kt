package com.zoffl.mybot.gateway.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult

sealed interface HiddenLaunchPlan {
    data class BringToFront(val taskId: Int, val alreadyTop: Boolean) : HiddenLaunchPlan
    data class StartInTask(val taskId: Int, val alreadyTop: Boolean) : HiddenLaunchPlan
    data class StartActivity(
        val createSeparateTask: Boolean,
        val targetAffinity: String,
        val alreadyTop: Boolean,
    ) : HiddenLaunchPlan
}

private const val TASK_REPLACE_FLAGS = Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
    Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
    Intent.FLAG_ACTIVITY_CLEAR_TASK or
    Intent.FLAG_ACTIVITY_CLEAR_TOP

fun planHiddenLaunch(
    context: Context,
    currentTasks: List<RunningTaskSummary>,
    displayId: Int,
    spec: IntentLaunchSpec,
    intent: Intent,
    resolved: ComponentName,
): HiddenLaunchPlan {
    val affinity = resolveTaskAffinity(context, intent, resolved)
    val existingOnHidden = currentTasks.firstOrNull { it.displayId == displayId && taskMatchesAffinity(context, it, affinity) }
    val hasOnOtherDisplay = currentTasks.any { it.displayId != displayId && taskMatchesAffinity(context, it, affinity) }
    if (existingOnHidden != null && intent.flags and TASK_REPLACE_FLAGS == 0) {
        return planExistingHiddenTask(context, currentTasks, displayId, spec, resolved, affinity, existingOnHidden, hasOnOtherDisplay)
    }
    return HiddenLaunchPlan.StartActivity(
        createSeparateTask = hasOnOtherDisplay,
        targetAffinity = affinity,
        alreadyTop = false,
    )
}

private fun planExistingHiddenTask(
    context: Context,
    currentTasks: List<RunningTaskSummary>,
    displayId: Int,
    spec: IntentLaunchSpec,
    resolved: ComponentName,
    affinity: String,
    existing: RunningTaskSummary,
    hasOnOtherDisplay: Boolean,
): HiddenLaunchPlan {
    val alreadyTop = currentTasks.firstOrNull { it.displayId == displayId }?.taskId == existing.taskId
    if (!hasExplicitLaunchPayload(spec) && matchesTaskEntryComponent(context, resolved, existing)) {
        return HiddenLaunchPlan.BringToFront(existing.taskId, alreadyTop)
    }
    val sameTopActivity = alreadyTop && existing.topActivity == resolved
    return if (hasOnOtherDisplay) {
        HiddenLaunchPlan.StartInTask(existing.taskId, sameTopActivity)
    } else {
        HiddenLaunchPlan.StartActivity(createSeparateTask = false, targetAffinity = affinity, alreadyTop = sameTopActivity)
    }
}

private fun hasExplicitLaunchPayload(spec: IntentLaunchSpec): Boolean =
    spec.uri != null ||
        spec.data != null ||
        spec.type != null ||
        spec.extras.isNotEmpty() ||
        (spec.action != null && spec.action != Intent.ACTION_MAIN)

private fun matchesTaskEntryComponent(
    context: Context,
    resolved: ComponentName,
    existing: RunningTaskSummary,
): Boolean =
    resolved == existing.topActivity ||
        resolved == existing.baseActivity ||
        resolved == existing.origActivity ||
        isLauncherComponent(context, resolved)

private fun isLauncherComponent(context: Context, resolved: ComponentName): Boolean {
    val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(resolved.packageName)
    val matches = captureResult({}) { context.packageManager.queryIntentActivities(query, 0) }
    if (matches !is Result.Success) return false
    return matches.value.any { it.activityInfo.packageName == resolved.packageName && it.activityInfo.name == resolved.className }
}

private fun resolveTaskAffinity(context: Context, intent: Intent, resolved: ComponentName): String {
    val fromIntent = captureResult({}) { intent.resolveActivityInfo(context.packageManager, 0)?.taskAffinity }
    if (fromIntent is Result.Success && !fromIntent.value.isNullOrEmpty()) return fromIntent.value
    return resolveComponentAffinity(context, resolved)
}

private fun resolveComponentAffinity(context: Context, component: ComponentName): String {
    val info = captureResult({}) { context.packageManager.getActivityInfo(component, 0).taskAffinity }
    return if (info is Result.Success && !info.value.isNullOrEmpty()) info.value else component.packageName
}

fun taskMatchesAffinity(context: Context, task: RunningTaskSummary, targetAffinity: String): Boolean {
    val component = task.baseActivity ?: task.topActivity ?: return false
    return resolveComponentAffinity(context, component) == targetAffinity
}

fun hasHiddenTargetMoved(active: HiddenDisplayTarget, currentTasks: List<RunningTaskSummary>): Boolean =
    currentTasks.any { it.taskId in active.taskIds() && it.displayId != active.displayId() }
