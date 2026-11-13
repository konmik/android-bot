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
) {
    constructor(task: ScheduledTask) : this(
        TaskReference.encode(task.id), task.name, task.schedule, task.action, task.cwd, task.timeoutSeconds,
        task.status, task.nextRunAt, task.lastRun?.let(::TaskRunDescription), task.priorRuns.map(::TaskRunDescription),
    )
}

@Serializable
data class TaskRunDescription(
    val due: String,
    val startedAt: String,
    val status: String,
    val finishedAt: String?,
    val output: String?,
    val error: String?,
) {
    constructor(run: TaskRun) : this(run.due, run.startedAt, run.status, run.finishedAt, run.output, run.error)
}
