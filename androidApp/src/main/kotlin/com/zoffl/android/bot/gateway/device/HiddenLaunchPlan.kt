package com.zoffl.android.bot.gateway.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult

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
    val existingOnHidden = findExistingHiddenTask(context, currentTasks, displayId, affinity)
    val hasOnOtherDisplay = hasAffinityOnOtherDisplay(context, currentTasks, displayId, affinity)
    return if (canReuseExistingTask(existingOnHidden, intent.flags)) {
        planExistingHiddenTask(context, currentTasks, displayId, spec, resolved, affinity, existingOnHidden!!, hasOnOtherDisplay)
    } else {
        HiddenLaunchPlan.StartActivity(createSeparateTask = hasOnOtherDisplay, targetAffinity = affinity, alreadyTop = false)
    }
}

private fun findExistingHiddenTask(
    context: Context,
    currentTasks: List<RunningTaskSummary>,
    displayId: Int,
    affinity: String,
): RunningTaskSummary? =
    currentTasks.firstOrNull { it.displayId == displayId && taskMatchesAffinity(context, it, affinity) }

private fun hasAffinityOnOtherDisplay(
    context: Context,
    currentTasks: List<RunningTaskSummary>,
    displayId: Int,
    affinity: String,
): Boolean =
    currentTasks.any { it.displayId != displayId && taskMatchesAffinity(context, it, affinity) }

private fun canReuseExistingTask(existing: RunningTaskSummary?, flags: Int): Boolean =
    existing != null && flags and TASK_REPLACE_FLAGS == 0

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
    val alreadyTop = isTaskTopOnDisplay(currentTasks, displayId, existing.taskId)
    if (shouldBringExistingToFront(context, spec, resolved, existing)) {
        return HiddenLaunchPlan.BringToFront(existing.taskId, alreadyTop)
    }
    return planLaunchIntoExistingTask(existing, affinity, hasOnOtherDisplay, alreadyTop && existing.topActivity == resolved)
}

private fun isTaskTopOnDisplay(currentTasks: List<RunningTaskSummary>, displayId: Int, taskId: Int): Boolean =
    currentTasks.firstOrNull { it.displayId == displayId }?.taskId == taskId

private fun shouldBringExistingToFront(
    context: Context,
    spec: IntentLaunchSpec,
    resolved: ComponentName,
    existing: RunningTaskSummary,
): Boolean = !hasExplicitLaunchPayload(spec) && matchesTaskEntryComponent(context, resolved, existing)

private fun planLaunchIntoExistingTask(
    existing: RunningTaskSummary,
    affinity: String,
    hasOnOtherDisplay: Boolean,
    sameTopActivity: Boolean,
): HiddenLaunchPlan = if (hasOnOtherDisplay) {
    HiddenLaunchPlan.StartInTask(existing.taskId, sameTopActivity)
} else {
    HiddenLaunchPlan.StartActivity(createSeparateTask = false, targetAffinity = affinity, alreadyTop = sameTopActivity)
}

private fun hasExplicitLaunchPayload(spec: IntentLaunchSpec): Boolean =
    hasExplicitUriOrData(spec) || hasExplicitExtrasOrAction(spec)

private fun hasExplicitUriOrData(spec: IntentLaunchSpec): Boolean =
    spec.uri != null || spec.data != null || spec.type != null

private fun hasExplicitExtrasOrAction(spec: IntentLaunchSpec): Boolean =
    spec.extras.isNotEmpty() || (spec.action != null && spec.action != Intent.ACTION_MAIN)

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
    val matches = (captureResult({}) { context.packageManager.queryIntentActivities(query, 0) } as? Result.Success)?.value
        ?: return false
    return hasMatchingLauncherActivity(matches, resolved)
}

private fun hasMatchingLauncherActivity(
    matches: List<ResolveInfo>,
    resolved: ComponentName,
): Boolean = matches.any { info ->
    (info.activityInfo.packageName == resolved.packageName) and (info.activityInfo.name == resolved.className)
}

private fun resolveTaskAffinity(context: Context, intent: Intent, resolved: ComponentName): String {
    val fromIntent = captureResult({}) { intent.resolveActivityInfo(context.packageManager, 0)?.taskAffinity }
    return nonEmptyResultValue(fromIntent) ?: resolveComponentAffinity(context, resolved)
}

private fun resolveComponentAffinity(context: Context, component: ComponentName): String {
    val info = captureResult({}) { context.packageManager.getActivityInfo(component, 0).taskAffinity }
    return nonEmptyResultValue(info) ?: component.packageName
}

private fun nonEmptyResultValue(result: Result<String?, Unit>): String? =
    if (result is Result.Success) nonEmptyOrNull(result.value) else null

private fun nonEmptyOrNull(value: String?): String? =
    if (value.isNullOrEmpty()) null else value

fun taskMatchesAffinity(context: Context, task: RunningTaskSummary, targetAffinity: String): Boolean {
    val component = task.baseActivity ?: task.topActivity ?: return false
    return resolveComponentAffinity(context, component) == targetAffinity
}

fun hasHiddenTargetMoved(active: HiddenDisplayTarget, currentTasks: List<RunningTaskSummary>): Boolean =
    currentTasks.any { it.taskId in active.taskIds() && it.displayId != active.displayId() }
