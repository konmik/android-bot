package com.zoffl.android.bot.ui.settings.schedule

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.stateful.permissions.AppPermissions
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.schedule.ScheduleState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

data class ScheduleHistorySummary(
    val pastTaskCount: Int,
    val recentRunCount: Int,
)

sealed interface ScheduleScreenState {
    data object Loading : ScheduleScreenState
    data object Unavailable : ScheduleScreenState
    data class Ready(
        val running: List<ScheduleTaskItem>,
        val upcoming: List<ScheduleTaskItem>,
        val history: ScheduleHistorySummary,
        val exactAlarmsMissing: Boolean,
    ) : ScheduleScreenState
}

private fun scheduleScreenStateOf(
    schedules: ScheduleState,
    projects: ProjectChatsState,
    permissions: AppPermissionState,
): ScheduleScreenState = when (schedules) {
    ScheduleState.Loading -> ScheduleScreenState.Loading
    is ScheduleState.Failed -> ScheduleScreenState.Unavailable
    is ScheduleState.Ready -> readyScheduleState(schedules, projects, permissions)
}

private fun readyScheduleState(
    schedules: ScheduleState.Ready,
    projects: ProjectChatsState,
    permissions: AppPermissionState,
): ScheduleScreenState.Ready {
    val allTasks = schedules.tasks.values
    val running = ArrayList<ScheduleTaskItem>()
    val upcoming = ArrayList<ScheduleTaskItem>()
    var pastCount = 0
    for (task in allTasks) {
        if (task.status == "running") {
            running.add(toScheduleTaskItem(task, projects))
        } else if (isActiveScheduleTask(task)) {
            upcoming.add(toScheduleTaskItem(task, projects))
        } else {
            pastCount++
        }
    }
    return ScheduleScreenState.Ready(
        running = sortRunningTasks(running),
        upcoming = sortUpcomingTasks(upcoming),
        history = ScheduleHistorySummary(
            pastTaskCount = pastCount,
            recentRunCount = collectRecentRuns(allTasks).size,
        ),
        exactAlarmsMissing = AppPermission.ExactAlarms in permissions.missing,
    )
}

class ScheduleViewModel(
    private val schedules: ScheduleTasks,
    projects: ProjectChats,
    permissions: AppPermissions,
    private val alarms: AndroidScheduleAlarms,
) : ViewModel() {
    private val stateful: Stateful<ScheduleScreenState> = stateful(
        scope = viewModelScope,
        initial = scheduleScreenStateOf(schedules.state.value, projects.state.value, permissions.state.value),
        reduce = { it },
        combined = combine(schedules.state, projects.state, permissions.state, ::scheduleScreenStateOf),
    )
    val state: StateFlow<ScheduleScreenState> = stateful.state

    init {
        if (schedules.state.value is ScheduleState.Loading) {
            viewModelScope.launch { schedules.tasks().handleFailure { } }
        }
    }

    suspend fun cancel(id: String): Result<Unit, String> = schedules.cancel(id)

    suspend fun delete(id: String): Result<Unit, String> = schedules.delete(id)

    suspend fun retry(): Result<Unit, String> = schedules.tasks().map { }

    fun openAlarmSettings(): Result<Unit, String> = alarms.openExactAlarmSettings()
}
