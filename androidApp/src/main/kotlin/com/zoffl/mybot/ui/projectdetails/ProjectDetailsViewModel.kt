package com.zoffl.mybot.ui.projectdetails

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.monitor.ProjectDiskSnapshot
import com.zoffl.mybot.gateway.schedule.ScheduledTask
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.projectCwd
import com.zoffl.mybot.stateful.schedule.ScheduleState
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.canonicalScheduleDirectory
import com.zoffl.mybot.ui.components.formatDiskReading
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private val projectDiskRowLabels = listOf(
    R.string.project_details_disk_folder,
    R.string.project_details_disk_session,
    R.string.project_details_disk_images,
)

data class ProjectDiskUsageRow(@StringRes val labelRes: Int, val value: UiText)

sealed interface ProjectDiskUsageState {
    data class Loading(val labelResIds: List<Int> = projectDiskRowLabels) : ProjectDiskUsageState
    data class Loaded(val rows: List<ProjectDiskUsageRow>) : ProjectDiskUsageState
}

sealed interface ProjectDetailReading {
    data object Loading : ProjectDetailReading
    data object None : ProjectDetailReading
    data object Unavailable : ProjectDetailReading
    data class Scheduled(val runAt: Instant) : ProjectDetailReading
}

sealed interface ProjectDetailsUiState {
    data object Loading : ProjectDetailsUiState
    data object Missing : ProjectDetailsUiState
    data object Deleted : ProjectDetailsUiState
    data class Ready(
        val name: String,
        val diskUsage: ProjectDiskUsageState,
        val nextScheduledRun: ProjectDetailReading,
    ) : ProjectDetailsUiState
}

private fun formatProjectDiskRows(snapshot: ProjectDiskSnapshot): List<ProjectDiskUsageRow> = listOf(
    ProjectDiskUsageRow(R.string.project_details_disk_folder, formatDiskReading(snapshot.folder)),
    ProjectDiskUsageRow(R.string.project_details_disk_session, formatDiskReading(snapshot.session)),
    ProjectDiskUsageRow(R.string.project_details_disk_images, formatDiskReading(snapshot.images)),
)

private fun isTaskUnderCwd(taskCwd: String, cwd: String): Boolean {
    val path = canonicalScheduleDirectory(taskCwd)
    return path == cwd || path.startsWith("$cwd/")
}

private fun parseInstantOrNull(value: String): Instant? =
    captureResult({}) { Instant.parse(value) }.getOrElse { null }

private fun scheduledRunInstant(task: ScheduledTask, cwd: String): Instant? {
    if (task.status == "cancelled" || !isTaskUnderCwd(task.cwd, cwd)) return null
    val nextRunAt = task.nextRunAt ?: return null
    return parseInstantOrNull(nextRunAt)
}

private fun earliestScheduledRun(tasks: Collection<ScheduledTask>, cwd: String): Instant? =
    tasks.mapNotNull { scheduledRunInstant(it, cwd) }.minOrNull()

private fun isUpcomingDay(days: Long): Boolean = days == 0L || days == 1L

private fun isWithinWeek(days: Long): Boolean = days in 2L..6L

private fun scheduledRunPattern(days: Long, sameYear: Boolean): String = when {
    isUpcomingDay(days) -> "HH:mm"
    isWithinWeek(days) -> "EEE, HH:mm"
    sameYear -> "MMM d, HH:mm"
    else -> "MMM d, yyyy, HH:mm"
}

private fun formatScheduledRunDay(days: Long, formatted: String): UiText = when (days) {
    0L -> UiText.Resource(R.string.project_details_today, listOf(formatted))
    1L -> UiText.Resource(R.string.project_details_tomorrow, listOf(formatted))
    else -> UiText.Literal(formatted)
}

fun formatScheduledRunInstant(
    instant: Instant,
    now: Instant,
    zone: ZoneId,
    locale: Locale,
): UiText {
    val nowDate = now.atZone(zone).toLocalDate()
    val target = instant.atZone(zone)
    val targetDate = target.toLocalDate()
    val days = ChronoUnit.DAYS.between(nowDate, targetDate)
    val pattern = scheduledRunPattern(days, targetDate.year == nowDate.year)
    val formatted = target.format(DateTimeFormatter.ofPattern(pattern, locale))
    return formatScheduledRunDay(days, formatted)
}

fun nextScheduledRunSummary(
    tasks: Collection<ScheduledTask>,
    folder: String,
    now: Instant,
    zone: ZoneId,
    locale: Locale,
): UiText {
    val earliest = earliestScheduledRun(tasks, projectCwd(folder)) ?: return UiText.Resource(R.string.project_details_not_scheduled)
    return formatScheduledRunInstant(earliest, now, zone, locale)
}

private fun nextScheduledReading(schedules: ScheduleState, folder: String): ProjectDetailReading =
    when (schedules) {
        ScheduleState.Loading -> ProjectDetailReading.Loading
        is ScheduleState.Ready -> earliestScheduledRun(schedules.tasks.values, projectCwd(folder))
            ?.let(ProjectDetailReading::Scheduled)
            ?: ProjectDetailReading.None
        is ScheduleState.Failed -> ProjectDetailReading.Unavailable
    }

private fun reduceProjectDetailsState(
    current: ProjectDetailsUiState?,
    projects: ProjectChatsState,
    schedules: ScheduleState,
    diskUsage: ProjectDiskUsageState,
    folder: String,
): ProjectDetailsUiState {
    if (current is ProjectDetailsUiState.Deleted) return ProjectDetailsUiState.Deleted
    val project = projects.projects.projects.firstOrNull { it.folder == folder }
    if (project == null) {
        return if (!projects.loaded) ProjectDetailsUiState.Loading else ProjectDetailsUiState.Missing
    }
    return ProjectDetailsUiState.Ready(
        name = project.name,
        diskUsage = diskUsage,
        nextScheduledRun = nextScheduledReading(schedules, folder),
    )
}

class ProjectDetailsViewModel(
    savedState: SavedStateHandle,
    private val projects: ProjectChats,
    private val monitor: DeviceSystemMonitor,
    private val schedules: ScheduleTasks,
) : ViewModel() {
    private val folder = savedState.get<String>("project-folder")!!
    private val mutableState = MutableStateFlow(
        reduceProjectDetailsState(
            current = null,
            projects = projects.state.value,
            schedules = schedules.state.value,
            diskUsage = ProjectDiskUsageState.Loading(),
            folder = folder,
        ),
    )
    val state: StateFlow<ProjectDetailsUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            combine(projects.state, schedules.state, ::Pair).collect { (projectState, scheduleState) ->
                mutableState.update { current ->
                    val diskUsage = (current as? ProjectDetailsUiState.Ready)?.diskUsage ?: ProjectDiskUsageState.Loading()
                    reduceProjectDetailsState(current, projectState, scheduleState, diskUsage, folder)
                }
            }
        }
        viewModelScope.launch {
            val snapshot = monitor.projectDisk(folder).getOrElse { ProjectDiskSnapshot() }
            currentCoroutineContext().ensureActive()
            val loadedDisk = ProjectDiskUsageState.Loaded(formatProjectDiskRows(snapshot))
            mutableState.update { current ->
                if (current is ProjectDetailsUiState.Ready) current.copy(diskUsage = loadedDisk) else current
            }
        }
        viewModelScope.launch { projects.initialize().handleFailure { } }
        viewModelScope.launch { schedules.tasks().handleFailure { } }
    }

    suspend fun delete(): Result<Unit, String> {
        val result = projects.delete(folder)
        if (result is Result.Success) {
            mutableState.update { ProjectDetailsUiState.Deleted }
        }
        return result
    }
}
