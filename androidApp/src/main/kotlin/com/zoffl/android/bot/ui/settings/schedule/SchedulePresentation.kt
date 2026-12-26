package com.zoffl.android.bot.ui.settings.schedule

import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskRun
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.projectCwd
import com.zoffl.android.bot.stateful.schedule.canonicalScheduleDirectory
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import java.time.Instant

enum class ScheduleTaskStatus {
    Running,
    Scheduled,
    Failed,
    Completed,
    Interrupted,
    Cancelled,
}

sealed interface ScheduleCadence {
    data class OneTime(val runAt: Instant?) : ScheduleCadence
    data class EveryMinutes(val minutes: Int) : ScheduleCadence
    data class Hourly(val minute: Int) : ScheduleCadence
    data class Daily(val hour: Int, val minute: Int) : ScheduleCadence
    data class Weekdays(val hour: Int, val minute: Int) : ScheduleCadence
    data object Repeating : ScheduleCadence
}

data class ScheduleLastRunItem(
    val dueAt: Instant?,
    val failed: Boolean,
    val summary: UiText,
)

data class ScheduleTaskItem(
    val id: String,
    val title: UiText,
    val description: UiText,
    val projectName: String?,
    val cadence: ScheduleCadence,
    val status: ScheduleTaskStatus,
    val nextRunAt: Instant?,
    val lastRun: ScheduleLastRunItem?,
)

data class ScheduleHistoryRunItem(
    val id: String,
    val taskTitle: UiText,
    val dueAt: Instant?,
    val status: ScheduleTaskStatus,
    val summary: UiText,
)

fun isActiveScheduleTask(task: ScheduledTask): Boolean =
    task.status == "running" || (task.status == "scheduled" && task.nextRunAt != null)

fun parseScheduleInstant(value: String): Instant? =
    captureResult({}) { Instant.parse(value) }.getOrElse { null }

fun parseScheduleCadence(schedule: TaskSchedule): ScheduleCadence = when (schedule) {
    is TaskSchedule.At -> ScheduleCadence.OneTime(parseScheduleInstant(schedule.at))
    is TaskSchedule.Cron -> parseCronCadence(schedule.cron)
}

private fun parseCronCadence(expression: String): ScheduleCadence {
    val parts = expression.trim().split(Regex("\\s+"))
    if (parts.size != 5 || parts[2] != "*" || parts[3] != "*") return ScheduleCadence.Repeating
    return parseWildcardDateCron(parts[0], parts[1], parts[4])
}

private fun parseWildcardDateCron(minutePart: String, hourPart: String, dowPart: String): ScheduleCadence = when (dowPart) {
    "*" -> parseEveryDayCron(minutePart, hourPart)
    "1-5" -> parseWeekdaysCron(minutePart, hourPart)
    else -> ScheduleCadence.Repeating
}

private fun parseEveryDayCron(minutePart: String, hourPart: String): ScheduleCadence {
    if (hourPart == "*") return parseHourlyOrIntervalCron(minutePart)
    val minute = parseBoundedInt(minutePart, 0, 59) ?: return ScheduleCadence.Repeating
    val hour = parseBoundedInt(hourPart, 0, 23) ?: return ScheduleCadence.Repeating
    return ScheduleCadence.Daily(hour, minute)
}

private fun parseHourlyOrIntervalCron(minutePart: String): ScheduleCadence {
    if (minutePart.startsWith("*/")) {
        val interval = parseBoundedInt(minutePart.removePrefix("*/"), 1, 59)
        return interval?.let(ScheduleCadence::EveryMinutes) ?: ScheduleCadence.Repeating
    }
    val minute = parseBoundedInt(minutePart, 0, 59)
    return minute?.let(ScheduleCadence::Hourly) ?: ScheduleCadence.Repeating
}

private fun parseWeekdaysCron(minutePart: String, hourPart: String): ScheduleCadence {
    val minute = parseBoundedInt(minutePart, 0, 59) ?: return ScheduleCadence.Repeating
    val hour = parseBoundedInt(hourPart, 0, 23) ?: return ScheduleCadence.Repeating
    return ScheduleCadence.Weekdays(hour, minute)
}

private fun parseBoundedInt(value: String, min: Int, max: Int): Int? =
    value.toIntOrNull()?.takeIf { it in min..max }

fun scheduleTaskStatusOf(status: String): ScheduleTaskStatus = when (status) {
    "running" -> ScheduleTaskStatus.Running
    "scheduled" -> ScheduleTaskStatus.Scheduled
    "failed" -> ScheduleTaskStatus.Failed
    "completed" -> ScheduleTaskStatus.Completed
    "interrupted" -> ScheduleTaskStatus.Interrupted
    "cancelled" -> ScheduleTaskStatus.Cancelled
    else -> ScheduleTaskStatus.Completed
}

fun scheduleRunSummaryOf(status: String): UiText = UiText.Resource(
    when (status) {
        "failed" -> R.string.schedule_run_failed_summary
        "interrupted" -> R.string.schedule_run_interrupted_summary
        "running" -> R.string.schedule_run_running_summary
        "cancelled" -> R.string.schedule_run_cancelled_summary
        else -> R.string.schedule_run_completed_summary
    },
)

fun scheduleTaskTitleOf(task: ScheduledTask): UiText {
    val trimmedName = task.name?.trim().orEmpty()
    if (trimmedName.isNotEmpty()) return UiText.Literal(trimmedName)
    return actionDefaultTitle(task.action)
}

private fun actionDefaultTitle(action: TaskAction): UiText = when (action) {
    is TaskAction.Pi -> action.prompt.trim().takeIf(String::isNotEmpty)?.let(UiText::Literal)
        ?: UiText.Resource(R.string.schedule_action_command_title)
    is TaskAction.Shell -> UiText.Resource(R.string.schedule_action_command_title)
    is TaskAction.AndroidIntent -> UiText.Resource(R.string.schedule_action_app_title)
}

private fun actionDescriptionOf(action: TaskAction): UiText = when (action) {
    is TaskAction.Pi -> UiText.Literal(action.prompt.trim())
    is TaskAction.Shell -> UiText.Resource(R.string.schedule_action_command_description)
    is TaskAction.AndroidIntent -> UiText.Resource(R.string.schedule_action_app_description)
}

private fun projectNameForCwd(cwd: String, projects: ProjectChatsState): String? {
    val canonical = canonicalScheduleDirectory(cwd)
    return projects.projects.projects.firstOrNull { projectCwd(it.folder) == canonical }?.name
}

fun toScheduleTaskItem(task: ScheduledTask, projects: ProjectChatsState): ScheduleTaskItem =
    ScheduleTaskItem(
        id = task.id,
        title = scheduleTaskTitleOf(task),
        description = actionDescriptionOf(task.action),
        projectName = projectNameForCwd(task.cwd, projects),
        cadence = parseScheduleCadence(task.schedule),
        status = scheduleTaskStatusOf(task.status),
        nextRunAt = task.nextRunAt?.let(::parseScheduleInstant),
        lastRun = task.lastRun?.let(::toLastRunItem),
    )

private fun toLastRunItem(run: TaskRun): ScheduleLastRunItem = ScheduleLastRunItem(
    dueAt = parseScheduleInstant(run.due),
    failed = run.status == "failed" || run.status == "interrupted",
    summary = scheduleRunSummaryOf(run.status),
)

fun collectRecentRuns(tasks: Collection<ScheduledTask>): List<ScheduleHistoryRunItem> {
    val items = ArrayList<ScheduleHistoryRunItem>()
    for (task in tasks) {
        val title = scheduleTaskTitleOf(task)
        for (run in listOfNotNull(task.lastRun) + task.priorRuns) {
            items.add(toHistoryRunItem(title, run))
        }
    }
    return items.sortedWith(compareByDescending<ScheduleHistoryRunItem> { it.dueAt ?: Instant.MIN }.thenBy { it.id })
}

private fun toHistoryRunItem(taskTitle: UiText, run: TaskRun): ScheduleHistoryRunItem =
    ScheduleHistoryRunItem(
        id = run.id,
        taskTitle = taskTitle,
        dueAt = parseScheduleInstant(run.due),
        status = scheduleTaskStatusOf(run.status),
        summary = scheduleRunSummaryOf(run.status),
    )

fun sortRunningTasks(tasks: List<ScheduleTaskItem>): List<ScheduleTaskItem> =
    tasks.sortedWith(compareByDescending<ScheduleTaskItem> { it.lastRun?.dueAt ?: Instant.MIN }.thenBy { it.id })

fun sortUpcomingTasks(tasks: List<ScheduleTaskItem>): List<ScheduleTaskItem> =
    tasks.sortedWith(compareBy<ScheduleTaskItem> { it.nextRunAt ?: Instant.MAX }.thenBy { it.id })

fun sortPastTasks(tasks: List<ScheduleTaskItem>): List<ScheduleTaskItem> =
    tasks.sortedWith(compareByDescending<ScheduleTaskItem> { it.lastRun?.dueAt ?: Instant.MIN }.thenBy { it.id })
