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
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

data class ProjectDiskUsageRow(@StringRes val labelRes: Int, val value: UiText?)

sealed interface ProjectDiskUsageState {
    data object Loading : ProjectDiskUsageState
    data class Loaded(val rows: List<ProjectDiskUsageRow>) : ProjectDiskUsageState
}

sealed interface ProjectDetailReading {
    data object Loading : ProjectDetailReading
    data class Loaded(val text: UiText) : ProjectDetailReading
}

sealed interface ProjectDetailsUiState {
    data object Missing : ProjectDetailsUiState
    data class Ready(
        val name: String,
        val diskUsage: ProjectDiskUsageState,
        val nextScheduledRun: ProjectDetailReading,
    ) : ProjectDetailsUiState
}

fun formatProjectDiskRows(snapshot: ProjectDiskSnapshot?): List<ProjectDiskUsageRow> = listOf(
    ProjectDiskUsageRow(R.string.project_details_disk_folder, snapshot?.folder?.let(::formatDiskReading)),
    ProjectDiskUsageRow(R.string.project_details_disk_session, snapshot?.session?.let(::formatDiskReading)),
    ProjectDiskUsageRow(R.string.project_details_disk_images, snapshot?.images?.let(::formatDiskReading)),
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

fun nextScheduledRunSummary(
    tasks: Collection<ScheduledTask>,
    folder: String,
    now: Instant,
    zone: ZoneId,
    locale: Locale,
): UiText {
    val earliest = earliestScheduledRun(tasks, projectCwd(folder)) ?: return UiText.Resource(R.string.project_details_not_scheduled)
    val nowDate = now.atZone(zone).toLocalDate()
    val target = earliest.atZone(zone)
    val targetDate = target.toLocalDate()
    val days = ChronoUnit.DAYS.between(nowDate, targetDate)
    val pattern = scheduledRunPattern(days, targetDate.year == nowDate.year)
    val formatted = target.format(DateTimeFormatter.ofPattern(pattern, locale))
    return formatScheduledRunDay(days, formatted)
}

private data class ProjectDetailsSnapshot(
    val projects: ProjectChatsState,
    val schedules: ScheduleState,
    val now: Instant,
    val zone: ZoneId,
    val locale: Locale,
)

private fun captureProjectDetailsSnapshot(projects: ProjectChatsState, schedules: ScheduleState) =
    ProjectDetailsSnapshot(projects, schedules, Instant.now(), ZoneId.systemDefault(), Locale.getDefault())

private fun projectDetailsState(
    snapshot: ProjectDetailsSnapshot,
    folder: String,
    currentDiskUsage: ProjectDiskUsageState,
): ProjectDetailsUiState {
    val project = snapshot.projects.projects.projects.firstOrNull { it.folder == folder }
        ?: return ProjectDetailsUiState.Missing
    val nextScheduledRun = when (val schedules = snapshot.schedules) {
        ScheduleState.Loading -> ProjectDetailReading.Loading
        is ScheduleState.Ready -> ProjectDetailReading.Loaded(
            nextScheduledRunSummary(schedules.tasks.values, folder, snapshot.now, snapshot.zone, snapshot.locale)
        )
        is ScheduleState.Failed -> ProjectDetailReading.Loaded(UiText.Resource(R.string.common_unavailable))
    }
    return ProjectDetailsUiState.Ready(
        name = project.name,
        diskUsage = currentDiskUsage,
        nextScheduledRun = nextScheduledRun,
    )
}

class ProjectDetailsViewModel(
    savedState: SavedStateHandle,
    private val projects: ProjectChats,
    private val monitor: DeviceSystemMonitor,
    private val schedules: ScheduleTasks,
) : ViewModel() {
    private val folder = savedState.get<String>("project-folder")!!

    private val stateful: Stateful<ProjectDetailsUiState> = stateful(
        scope = viewModelScope,
        initial = projectDetailsState(captureProjectDetailsSnapshot(projects.state.value, schedules.state.value), folder, ProjectDiskUsageState.Loading),
        reduce = { snapshot ->
            projectDetailsState(
                snapshot,
                folder,
                (this as? ProjectDetailsUiState.Ready)?.diskUsage ?: ProjectDiskUsageState.Loading,
            )
        },
        combined = combine(projects.state, schedules.state, ::captureProjectDetailsSnapshot),
    )
    val state: StateFlow<ProjectDetailsUiState> = stateful.state

    init {
        viewModelScope.launch {
            val snapshot = monitor.projectDisk(folder).getOrElse { ProjectDiskSnapshot() }
            currentCoroutineContext().ensureActive()
            val rows = formatProjectDiskRows(snapshot)
            stateful.update {
                if (this is ProjectDetailsUiState.Ready) copy(diskUsage = ProjectDiskUsageState.Loaded(rows)) else this
            }
        }
        viewModelScope.launch {
            schedules.tasks().handleFailure { }
        }
    }

    suspend fun delete(): Result<Unit, String> = projects.delete(folder)
}
