package com.zoffl.mybot.stateful.schedule

import kotlinx.serialization.Serializable

@Serializable
data class ScheduledTaskDescription(
    val id: String,
    val name: String?,
    val schedule: TaskSchedule,
    val action: TaskAction,
    val cwd: String,
    val timeoutSeconds: Long,
    val status: String,
    val nextRunAt: String?,
    val lastRun: TaskRunDescription?,
    val priorRuns: List<TaskRunDescription>,
)

@Serializable
data class TaskRunDescription(
    val due: String,
    val startedAt: String,
    val status: String,
    val finishedAt: String?,
    val output: String?,
    val error: String?,
)

fun ScheduledTask.toDescription(): ScheduledTaskDescription = ScheduledTaskDescription(
    id = TaskReference.encode(id),
    name = name,
    schedule = schedule,
    action = action,
    cwd = cwd,
    timeoutSeconds = timeoutSeconds,
    status = status,
    nextRunAt = nextRunAt,
    lastRun = lastRun?.toDescription(),
    priorRuns = priorRuns.map(TaskRun::toDescription),
)

fun TaskRun.toDescription(): TaskRunDescription =
    TaskRunDescription(due, startedAt, status, finishedAt, output, error)
