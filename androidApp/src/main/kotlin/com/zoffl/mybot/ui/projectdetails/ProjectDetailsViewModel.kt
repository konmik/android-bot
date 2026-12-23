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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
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
    data class Loaded(val text: UiText) : ProjectDetailReading
}

sealed interface ProjectDeleteState {
    data object Idle : ProjectDeleteState
    data class Confirming(val error: String? = null) : ProjectDeleteState
    data object Deleting : ProjectDeleteState
}

sealed interface ProjectDetailsUiState {
    data object Loading : ProjectDetailsUiState
    data object Missing : ProjectDetailsUiState
    data object Deleted : ProjectDetailsUiState
    data class Ready(
        val name: String,
        val diskUsage: ProjectDiskUsageState,
        val nextScheduledRun: ProjectDetailReading,
        val deleteState: ProjectDeleteState = ProjectDeleteState.Idle,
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
    val diskUsage: ProjectDiskUsageState,
    val now: Instant,
    val zone: ZoneId,
    val locale: Locale,
)

private fun captureProjectDetailsSnapshot(
    projects: ProjectChatsState,
    schedules: ScheduleState,
    diskUsage: ProjectDiskUsageState,
) = ProjectDetailsSnapshot(projects, schedules, diskUsage, Instant.now(), ZoneId.systemDefault(), Locale.getDefault())

private fun nextScheduledReading(snapshot: ProjectDetailsSnapshot, folder: String): ProjectDetailReading =
    when (val schedules = snapshot.schedules) {
        ScheduleState.Loading -> ProjectDetailReading.Loading
        is ScheduleState.Ready -> ProjectDetailReading.Loaded(
            nextScheduledRunSummary(schedules.tasks.values, folder, snapshot.now, snapshot.zone, snapshot.locale),
        )
        is ScheduleState.Failed -> ProjectDetailReading.Loaded(UiText.Resource(R.string.common_unavailable))
    }

private fun reduceProjectDetailsState(
    current: ProjectDetailsUiState?,
    snapshot: ProjectDetailsSnapshot,
    folder: String,
    overrideDeleteState: ProjectDeleteState? = null,
): ProjectDetailsUiState {
    if (current is ProjectDetailsUiState.Deleted) return ProjectDetailsUiState.Deleted
    val nextScheduledRun = nextScheduledReading(snapshot, folder)
    if (overrideDeleteState == null && current is ProjectDetailsUiState.Ready && current.deleteState is ProjectDeleteState.Deleting) {
        return current.copy(diskUsage = snapshot.diskUsage, nextScheduledRun = nextScheduledRun)
    }
    val project = snapshot.projects.projects.projects.firstOrNull { it.folder == folder }
    if (project == null) {
        return if (!snapshot.projects.loaded) ProjectDetailsUiState.Loading else ProjectDetailsUiState.Missing
    }
    val deleteState = overrideDeleteState ?: (current as? ProjectDetailsUiState.Ready)?.deleteState ?: ProjectDeleteState.Idle
    return ProjectDetailsUiState.Ready(
        name = project.name,
        diskUsage = snapshot.diskUsage,
        nextScheduledRun = nextScheduledRun,
        deleteState = deleteState,
    )
}

private fun diskUsageFlow(monitor: DeviceSystemMonitor, folder: String): Flow<ProjectDiskUsageState> = flow {
    emit(ProjectDiskUsageState.Loading())
    val snapshot = monitor.projectDisk(folder).getOrElse { ProjectDiskSnapshot() }
    currentCoroutineContext().ensureActive()
    emit(ProjectDiskUsageState.Loaded(formatProjectDiskRows(snapshot)))
}

class ProjectDetailsViewModel(
    savedState: SavedStateHandle,
    private val projects: ProjectChats,
    monitor: DeviceSystemMonitor,
    private val schedules: ScheduleTasks,
) : ViewModel() {
    private val folder = savedState.get<String>("project-folder")!!

    private val stateful: Stateful<ProjectDetailsUiState> = stateful(
        scope = viewModelScope,
        initial = reduceProjectDetailsState(
            null,
            captureProjectDetailsSnapshot(projects.state.value, schedules.state.value, ProjectDiskUsageState.Loading()),
            folder,
        ),
        reduce = { snapshot -> reduceProjectDetailsState(this, snapshot, folder) },
        combined = combine(projects.state, schedules.state, diskUsageFlow(monitor, folder), ::captureProjectDetailsSnapshot),
    )
    val state: StateFlow<ProjectDetailsUiState> = stateful.state

    init {
        viewModelScope.launch { projects.initialize().handleFailure { } }
        viewModelScope.launch { schedules.tasks().handleFailure { } }
    }

    fun requestDelete() {
        stateful.update {
            if (this is ProjectDetailsUiState.Ready && deleteState !is ProjectDeleteState.Deleting) {
                copy(deleteState = ProjectDeleteState.Confirming())
            } else {
                this
            }
        }
    }

    fun cancelDelete() {
        stateful.update {
            if (this is ProjectDetailsUiState.Ready && deleteState is ProjectDeleteState.Confirming) {
                copy(deleteState = ProjectDeleteState.Idle)
            } else {
                this
            }
        }
    }

    private fun reconcileAfterDelete(nextDeleteState: ProjectDeleteState) {
        val currentProjects = projects.state.value
        val currentSchedules = schedules.state.value
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val locale = Locale.getDefault()
        stateful.update {
            val diskUsage = (this as? ProjectDetailsUiState.Ready)?.diskUsage ?: ProjectDiskUsageState.Loading()
            val snapshot = ProjectDetailsSnapshot(currentProjects, currentSchedules, diskUsage, now, zone, locale)
            reduceProjectDetailsState(this, snapshot, folder, overrideDeleteState = nextDeleteState)
        }
    }

    suspend fun delete(): Result<Unit, String> {
        var outcome: Result<Unit, String> = Result.Failure("Project is no longer available.")
        val job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val current = state.value
            if (current !is ProjectDetailsUiState.Ready || current.deleteState is ProjectDeleteState.Deleting) {
                return@launch
            }
            stateful.update {
                if (this is ProjectDetailsUiState.Ready && deleteState !is ProjectDeleteState.Deleting) {
                    copy(deleteState = ProjectDeleteState.Deleting)
                } else {
                    this
                }
            }
            if ((state.value as? ProjectDetailsUiState.Ready)?.deleteState !is ProjectDeleteState.Deleting) {
                return@launch
            }
            var settled = false
            try {
                val result = projects.delete(folder)
                outcome = result
                settled = true
                when (result) {
                    is Result.Success -> stateful.update { ProjectDetailsUiState.Deleted }
                    is Result.Failure -> reconcileAfterDelete(ProjectDeleteState.Confirming(result.error))
                }
            } finally {
                if (!settled) reconcileAfterDelete(ProjectDeleteState.Confirming())
            }
        }
        job.join()
        return outcome
    }
}
