package com.zoffl.android.bot.ui.settings.schedule

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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

sealed interface ScheduleHistoryScreenState {
    data object Loading : ScheduleHistoryScreenState
    data object Unavailable : ScheduleHistoryScreenState
    data class Ready(
        val pastTasks: List<ScheduleTaskItem>,
        val recentRuns: List<ScheduleHistoryRunItem>,
    ) : ScheduleHistoryScreenState
}

private fun scheduleHistoryStateOf(
    schedules: ScheduleState,
    projects: ProjectChatsState,
): ScheduleHistoryScreenState = when (schedules) {
    ScheduleState.Loading -> ScheduleHistoryScreenState.Loading
    is ScheduleState.Failed -> ScheduleHistoryScreenState.Unavailable
    is ScheduleState.Ready -> readyHistoryState(schedules, projects)
}

private fun readyHistoryState(
    schedules: ScheduleState.Ready,
    projects: ProjectChatsState,
): ScheduleHistoryScreenState.Ready {
    val allTasks = schedules.tasks.values
    val pastTasks = allTasks.filterNot(::isActiveScheduleTask).map { toScheduleTaskItem(it, projects) }
    return ScheduleHistoryScreenState.Ready(
        pastTasks = sortPastTasks(pastTasks),
        recentRuns = collectRecentRuns(allTasks),
    )
}

class ScheduleHistoryViewModel(
    private val schedules: ScheduleTasks,
    projects: ProjectChats,
) : ViewModel() {
    private val stateful: Stateful<ScheduleHistoryScreenState> = stateful(
        scope = viewModelScope,
        initial = scheduleHistoryStateOf(schedules.state.value, projects.state.value),
        reduce = { it },
        combined = combine(schedules.state, projects.state, ::scheduleHistoryStateOf),
    )
    val state: StateFlow<ScheduleHistoryScreenState> = stateful.state

    init {
        if (schedules.state.value is ScheduleState.Loading) {
            viewModelScope.launch { schedules.tasks().handleFailure { } }
        }
    }

    suspend fun delete(id: String): Result<Unit, String> = schedules.delete(id)

    suspend fun retry(): Result<Unit, String> = schedules.tasks().map { }
}
