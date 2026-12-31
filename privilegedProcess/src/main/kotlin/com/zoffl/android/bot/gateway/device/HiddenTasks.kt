package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import java.lang.reflect.Method
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class RunningTaskSummary(
    val taskId: Int,
    val displayId: Int,
    val topActivity: ComponentName?,
    val baseActivity: ComponentName? = null,
    val origActivity: ComponentName? = null,
)

data class ResolvedLaunchActivity(
    val component: ComponentName,
    val taskAffinity: String,
    val replacesTask: Boolean,
    val isLauncherComponent: Boolean,
    val launchUri: String,
    val separateTaskLaunchUri: String,
)

data class HiddenTaskSelection(
    val bringToFrontTaskId: Int?,
    val startInTaskId: Int?,
    val createSeparateTask: Boolean,
    val targetAffinity: String,
    val alreadyTop: Boolean,
)

private const val TASK_REPLACE_FLAGS = Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
    Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
    Intent.FLAG_ACTIVITY_CLEAR_TASK or
    Intent.FLAG_ACTIVITY_CLEAR_TOP

fun selectHiddenLaunchTarget(
    currentTasks: List<RunningTaskSummary>,
    taskAffinities: Map<Int, String>,
    displayId: Int,
    spec: IntentLaunchSpec,
    resolved: ResolvedLaunchActivity,
): HiddenTaskSelection {
    val affinity = resolved.taskAffinity
    val existingOnHidden = currentTasks.firstOrNull { (it.displayId == displayId) and (taskAffinities[it.taskId] == affinity) }
    val hasOnOtherDisplay = currentTasks.any { (it.displayId != displayId) and (taskAffinities[it.taskId] == affinity) }
    return if (existingOnHidden != null && !resolved.replacesTask) {
        selectExistingHiddenTask(currentTasks, displayId, spec, resolved, existingOnHidden, hasOnOtherDisplay)
    } else {
        HiddenTaskSelection(null, null, hasOnOtherDisplay, affinity, false)
    }
}

private fun selectExistingHiddenTask(
    currentTasks: List<RunningTaskSummary>,
    displayId: Int,
    spec: IntentLaunchSpec,
    resolved: ResolvedLaunchActivity,
    existing: RunningTaskSummary,
    hasOnOtherDisplay: Boolean,
): HiddenTaskSelection {
    val alreadyTop = isTopTaskOnDisplay(currentTasks, displayId, existing.taskId)
    return if (canBringExistingTaskToFront(spec, resolved, existing)) {
        HiddenTaskSelection(existing.taskId, null, false, resolved.taskAffinity, alreadyTop)
    } else {
        selectLaunchInExistingTask(resolved, existing, alreadyTop, hasOnOtherDisplay)
    }
}

private fun isTopTaskOnDisplay(currentTasks: List<RunningTaskSummary>, displayId: Int, taskId: Int): Boolean {
    val top = topTaskOnDisplay(currentTasks, displayId) ?: return false
    return top.taskId == taskId
}

private fun topTaskOnDisplay(currentTasks: List<RunningTaskSummary>, displayId: Int): RunningTaskSummary? {
    for (task in currentTasks) {
        if (task.displayId == displayId) return task
    }
    return null
}

private fun canBringExistingTaskToFront(
    spec: IntentLaunchSpec,
    resolved: ResolvedLaunchActivity,
    existing: RunningTaskSummary,
): Boolean = (!hasExplicitLaunchPayload(spec)) and matchesTaskEntryComponent(resolved, existing)

private fun selectLaunchInExistingTask(
    resolved: ResolvedLaunchActivity,
    existing: RunningTaskSummary,
    alreadyTop: Boolean,
    hasOnOtherDisplay: Boolean,
): HiddenTaskSelection {
    val sameTop = alreadyTop and (existing.topActivity == resolved.component)
    val startInTaskId = if (hasOnOtherDisplay) existing.taskId else null
    return HiddenTaskSelection(null, startInTaskId, false, resolved.taskAffinity, sameTop)
}

private fun hasExplicitLaunchPayload(spec: IntentLaunchSpec): Boolean =
    hasExplicitUriOrData(spec) || hasExplicitExtrasOrAction(spec)

private fun hasExplicitUriOrData(spec: IntentLaunchSpec): Boolean =
    spec.uri != null || spec.data != null || spec.type != null

private fun hasExplicitExtrasOrAction(spec: IntentLaunchSpec): Boolean =
    spec.extras.isNotEmpty() || (spec.action != null && spec.action != Intent.ACTION_MAIN)

private fun matchesTaskEntryComponent(resolved: ResolvedLaunchActivity, existing: RunningTaskSummary): Boolean =
    resolved.component == existing.topActivity ||
        resolved.component == existing.baseActivity ||
        resolved.component == existing.origActivity ||
        resolved.isLauncherComponent

@SuppressLint("PrivateApi")
class HiddenTasks(
    private val context: Context,
    private val shell: HiddenShell,
    private val dispatchers: AppDispatchers,
) {
    private class TaskServiceBinding(
        val service: Any,
        val getTasks: Method,
        val taskArguments: Array<Any?>,
    )

    private val taskManagerClass: Class<*> = Class.forName("android.app.IActivityTaskManager")
    @Volatile private var binding: TaskServiceBinding? = null

    suspend fun initialize(): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        resolveBinding().map {}
    }

    suspend fun listRunningTasks(): Result<List<RunningTaskSummary>, DeviceError> = withContext(dispatchers.io) {
        listRunningTasksBlocking()
    }

    suspend fun resolveActivity(spec: IntentLaunchSpec): Result<ResolvedLaunchActivity, DeviceError> = withContext(dispatchers.io) {
        resolveActivityBlocking(spec)
    }

    suspend fun resolveTaskAffinities(currentTasks: List<RunningTaskSummary>): Map<Int, String> = withContext(dispatchers.io) {
        val result = LinkedHashMap<Int, String>(currentTasks.size)
        for ([taskId, _, topActivity, baseActivity] in currentTasks) {
            val component = baseActivity ?: topActivity ?: continue
            result[taskId] = resolveComponentAffinity(component)
        }
        result
    }

    suspend fun startActivity(
        spec: IntentLaunchSpec,
        displayId: Int,
        taskId: Int? = null,
    ): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        val intent = buildIntent(spec).getOrElse { return@withContext Result.Failure(it.copy(code = "intent_failed")) }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivityBlocking(intent, displayId, taskId)
    }

    suspend fun startActivityUri(displayId: Int, launchUri: String): Result<Unit, DeviceError> =
        shell.run("am", "start", "-W", "--display", displayId.toString(), launchUri).map {}

    suspend fun moveTaskToFront(taskId: Int, displayId: Int): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        val bound = resolveBinding().getOrElse { return@withContext Result.Failure(it) }
        invokeTaskManager("intent_failed") {
            val options = ActivityOptions.makeBasic().apply { launchDisplayId = displayId }
            taskManagerClass.getMethod(
                "moveTaskToFront",
                Class.forName("android.app.IApplicationThread"),
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Bundle::class.java,
            ).invoke(bound.service, null, "com.android.shell", taskId, 0, options.toBundle())
            Result.Success(Unit)
        }
    }

    suspend fun removeTasksOnDisplay(displayId: Int): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        currentCoroutineContext().ensureActive()
        val bound = resolveBinding().getOrElse { return@withContext Result.Failure(it) }
        val current = listRunningTasksBlocking().getOrElse { return@withContext Result.Failure(it) }
        removeMatchingTasks(bound.service, current, displayId)
    }

    private suspend fun removeMatchingTasks(
        service: Any,
        current: List<RunningTaskSummary>,
        targetDisplayId: Int,
    ): Result<Unit, DeviceError> {
        val removeTask = findRemoveTaskMethod().getOrElse { return Result.Failure(it) }
        var firstFailure: DeviceError? = null
        for (task in current) {
            firstFailure = keepFirstError(firstFailure, removeTaskOnDisplay(service, removeTask, task, targetDisplayId))
        }
        return finishTaskRemoval(firstFailure)
    }

    private fun findRemoveTaskMethod(): Result<Method, DeviceError> =
        captureResult({ DeviceError("adb_failed", it.message ?: "Could not remove tasks.") }) {
            taskManagerClass.getMethod("removeTask", Int::class.javaPrimitiveType)
        }

    private suspend fun removeTaskOnDisplay(
        service: Any,
        removeTask: Method,
        task: RunningTaskSummary,
        targetDisplayId: Int,
    ): DeviceError? {
        if (task.displayId != targetDisplayId) return null
        currentCoroutineContext().ensureActive()
        return failureErrorOf(invokeRemoveTask(service, removeTask, task.taskId))
    }

    private fun keepFirstError(current: DeviceError?, next: DeviceError?): DeviceError? = current ?: next

    private fun failureErrorOf(result: Result<Unit, DeviceError>): DeviceError? = when (result) {
        is Result.Success -> null
        is Result.Failure -> result.error
    }

    private fun finishTaskRemoval(firstFailure: DeviceError?): Result<Unit, DeviceError> =
        if (firstFailure != null) Result.Failure(firstFailure) else Result.Success(Unit)

    private suspend fun invokeRemoveTask(service: Any, removeTask: Method, taskId: Int): Result<Unit, DeviceError> = try {
        removeTask.invoke(service, taskId)
        Result.Success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        val cause = unwrapInvocationTarget(error)
        Result.Failure(DeviceError("adb_failed", cause.message ?: cause.toString()))
    }

    private fun resolveActivityBlocking(spec: IntentLaunchSpec): Result<ResolvedLaunchActivity, DeviceError> {
        val intent = buildIntent(spec).getOrElse { return Result.Failure(it) }
        val resolved = intent.resolveActivity(context.packageManager)
            ?: return Result.Failure(DeviceError("hidden_launch_failed", "No app can open the hidden intent."))
        val affinity = resolveTaskAffinity(intent, resolved)
        val singleUri = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).toUri(Intent.URI_INTENT_SCHEME)
        val separateUri = Intent(intent)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            .toUri(Intent.URI_INTENT_SCHEME)
        return Result.Success(
            ResolvedLaunchActivity(
                component = resolved,
                taskAffinity = affinity,
                replacesTask = intent.flags and TASK_REPLACE_FLAGS != 0,
                isLauncherComponent = isLauncherComponent(resolved),
                launchUri = singleUri,
                separateTaskLaunchUri = separateUri,
            ),
        )
    }

    private fun buildIntent(spec: IntentLaunchSpec): Result<Intent, DeviceError> =
        captureResult({ error -> DeviceError("invalid_arguments", error.message ?: "Invalid intent arguments.") }) {
            buildRawIntent(spec)
        }.flatMap { it }

    private fun buildRawIntent(spec: IntentLaunchSpec): Result<Intent, DeviceError> {
        if (spec.uri != null) return Result.Success(Intent.parseUri(spec.uri, Intent.URI_INTENT_SCHEME))
        val pkg = spec.packageName
        if (pkg != null && isLauncherOnly(spec)) return buildLauncherIntent(pkg, spec.extras)
        return buildExplicitIntent(spec)
    }

    private fun isLauncherOnly(spec: IntentLaunchSpec): Boolean =
        spec.action == null && spec.data == null && spec.component == null

    private fun buildLauncherIntent(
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
        spec.categories.forEach(intent::addCategory)
        addExtras(intent, spec.extras)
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

    private fun addExtras(intent: Intent, extras: Map<String, IntentExtraValue>) {
        extras.forEach { [key, value] -> putExtra(intent, key, value) }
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

    private fun isLauncherComponent(resolved: ComponentName): Boolean {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(resolved.packageName)
        val matches = (captureResult({}) { context.packageManager.queryIntentActivities(query, 0) } as? Result.Success)?.value
            ?: return false
        return hasMatchingLauncherActivity(matches, resolved)
    }

    private fun hasMatchingLauncherActivity(matches: List<ResolveInfo>, resolved: ComponentName): Boolean =
        matches.any { info ->
            (info.activityInfo.packageName == resolved.packageName) and (info.activityInfo.name == resolved.className)
        }

    private fun resolveTaskAffinity(intent: Intent, resolved: ComponentName): String {
        val fromIntent = captureResult({}) { intent.resolveActivityInfo(context.packageManager, 0)?.taskAffinity }
        return nonEmptyResultValue(fromIntent) ?: resolveComponentAffinity(resolved)
    }

    private fun resolveComponentAffinity(component: ComponentName): String {
        val info = captureResult({}) { context.packageManager.getActivityInfo(component, 0).taskAffinity }
        return nonEmptyResultValue(info) ?: component.packageName
    }

    private fun nonEmptyResultValue(result: Result<String?, Unit>): String? =
        if (result is Result.Success) nonEmptyOrNull(result.value) else null

    private fun nonEmptyOrNull(value: String?): String? =
        if (value.isNullOrEmpty()) null else value

    private fun listRunningTasksBlocking(): Result<List<RunningTaskSummary>, DeviceError> {
        val bound = resolveBinding().getOrElse { return Result.Failure(it) }
        return captureResult({ error -> DeviceError("adb_failed", error.message ?: "Android cannot report app task displays.") }) {
            val result = ArrayList<RunningTaskSummary>()
            for (raw in bound.getTasks.invoke(bound.service, *bound.taskArguments) as List<*>) {
                val task = raw as ActivityManager.RunningTaskInfo
                val displayId = task.javaClass.getField("displayId").getInt(task)
                result.add(RunningTaskSummary(task.taskId, displayId, task.topActivity, task.baseActivity, task.origActivity))
            }
            result
        }
    }

    private fun startActivityBlocking(intent: Intent, displayId: Int, taskId: Int?): Result<Unit, DeviceError> {
        val bound = resolveBinding().getOrElse { return Result.Failure(it) }
        return invokeTaskManager("intent_failed") {
            val result = invokeStartActivityAsUser(bound.service, intent, buildLaunchOptions(displayId, taskId))
            if (result < 0) Result.Failure(DeviceError("intent_failed", "Android rejected the intent with result $result"))
            else Result.Success(Unit)
        }
    }

    private fun <T> invokeTaskManager(errorCode: String, block: () -> Result<T, DeviceError>): Result<T, DeviceError> = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val cause = unwrapInvocationTarget(error)
        Result.Failure(DeviceError(errorCode, cause.message ?: cause.toString()))
    }

    private fun buildLaunchOptions(displayId: Int, taskId: Int?): Bundle {
        val options = ActivityOptions.makeBasic().apply { launchDisplayId = displayId }
        if (taskId != null) {
            ActivityOptions::class.java.getMethod("setLaunchTaskId", Int::class.javaPrimitiveType)
                .invoke(options, taskId)
        }
        return options.toBundle()
    }

    private fun invokeStartActivityAsUser(service: Any, intent: Intent, options: Bundle): Int =
        taskManagerClass.getMethod(
            "startActivityAsUser",
            Class.forName("android.app.IApplicationThread"), String::class.java, String::class.java, Intent::class.java, String::class.java,
            IBinder::class.java, String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Class.forName("android.app.ProfilerInfo"), Bundle::class.java, Int::class.javaPrimitiveType,
        ).invoke(service, null, "com.android.shell", null, intent, intent.type, null, null, 0, 0, null, options, Process.myUid() / 100000) as Int

    private fun resolveBinding(): Result<TaskServiceBinding, DeviceError> {
        binding?.let { return Result.Success(it) }
        return try {
            bindTaskService()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(DeviceError("adb_failed", error.message ?: "Android cannot report app task displays."))
        }
    }

    private fun bindTaskService(): Result<TaskServiceBinding, DeviceError> {
        val service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
            ?: return Result.Failure(DeviceError("adb_failed", "Android cannot report app task displays."))
        val found = findGetTasksMethod()
            ?: return Result.Failure(DeviceError("adb_failed", "Android cannot report app task displays."))
        val created = TaskServiceBinding(service, found.first, found.second)
        binding = created
        return Result.Success(created)
    }

    private fun findGetTasksMethod(): Pair<Method, Array<Any?>>? {
        for (method in taskManagerClass.methods) {
            if (method.name != "getTasks") continue
            val values = buildTaskArguments(method.parameterTypes) ?: continue
            return method to values
        }
        return null
    }

    private fun buildTaskArguments(types: Array<Class<*>>): Array<Any?>? {
        if (!startsWithIntParameter(types)) return null
        return fillTaskArguments(types)
    }

    private fun startsWithIntParameter(types: Array<Class<*>>): Boolean =
        types.isNotEmpty() && types[0] == Int::class.javaPrimitiveType

    private fun fillTaskArguments(types: Array<Class<*>>): Array<Any?>? {
        val values = arrayOfNulls<Any>(types.size)
        values[0] = 200
        for (i in 1 until types.size) {
            values[i] = defaultTaskArgument(types[i]) ?: return null
        }
        return values
    }

    private fun defaultTaskArgument(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> -1
        else -> null
    }
}
