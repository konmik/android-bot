package com.zoffl.android.bot.ui.projectdetails

import androidx.lifecycle.SavedStateHandle
import com.zoffl.android.bot.fixtures.mockAnalyticsTracker
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.gateway.monitor.DiskReading
import com.zoffl.android.bot.gateway.monitor.ProjectDiskSnapshot
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.schedule.ScheduleState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.test.assertIs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectDetailsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    private fun task(
        id: String,
        cwd: String,
        nextRunAt: String?,
        status: String = "scheduled",
    ) = ScheduledTask(
        id = id,
        schedule = TaskSchedule.At(nextRunAt ?: "2026-06-01T10:00:00Z"),
        action = TaskAction.Pi("ping"),
        cwd = cwd,
        generation = "gen-$id",
        requestId = "req-$id",
        status = status,
        nextRunAt = nextRunAt,
    )

    private fun projectsState(vararg items: Project) = ProjectChatsState(
        projects = ProjectsState(items.toList()),
        loaded = true,
    )

    @Test
    fun nextScheduledRunFiltersMatchesAndPicksEarliest() = runTest(dispatcher) {
        val tasks = listOf(
            task("other", "/projects/alpha-other", "2026-06-10T09:15:00Z"),
            task("cancelled", "/projects/alpha", "2026-06-10T09:30:00Z", status = "cancelled"),
            task("null-next", "/projects/alpha", null),
            task("bad-time", "/projects/alpha", "not-a-timestamp"),
            task("later", "/projects/alpha/", "2026-06-10T18:00:00Z"),
            task("nested-earlier", "/projects/alpha/sub", "2026-06-10T14:30:00Z"),
        )
        val projects = mockk<ProjectChats> {
            every { state } returns MutableStateFlow(projectsState(Project("Alpha", "alpha"), Project("Beta", "beta")))
            coEvery { initialize() } returns Result.Success(Unit)
        }
        val monitor = mockk<DeviceSystemMonitor> {
            coEvery { projectDisk(any()) } returns Result.Success(ProjectDiskSnapshot())
        }
        val schedules = mockk<ScheduleTasks> {
            every { state } returns MutableStateFlow<ScheduleState>(ScheduleState.Ready(tasks.associateBy { it.id }))
            coEvery { tasks() } returns Result.Success(tasks)
        }
        val alpha = ProjectDetailsViewModel(SavedStateHandle(mapOf("project-folder" to "alpha")), projects, monitor, schedules, mockAnalyticsTracker())
        val beta = ProjectDetailsViewModel(SavedStateHandle(mapOf("project-folder" to "beta")), projects, monitor, schedules, mockAnalyticsTracker())
        store.put("alpha", alpha)
        store.put("beta", beta)

        assertEquals(
            NextScheduledRunState.Scheduled(Instant.parse("2026-06-10T14:30:00Z")),
            assertIs<ProjectDetailsUiState.Ready>(alpha.state.value).nextScheduledRun,
        )
        assertEquals(
            NextScheduledRunState.None,
            assertIs<ProjectDetailsUiState.Ready>(beta.state.value).nextScheduledRun,
        )
    }

    @Test
    fun formatScheduledRunInstantFormatsDateRangesWithExplicitLocale() {
        val zone = ZoneId.of("UTC")
        val now = Instant.parse("2026-06-10T09:00:00Z")

        val today = Instant.parse("2026-06-10T14:30:00Z")
        assertEquals(
            UiText.Resource(R.string.project_details_today, listOf("14:30")),
            formatScheduledRunInstant(today, now, zone, Locale.US),
        )

        val tomorrow = Instant.parse("2026-06-11T08:05:00Z")
        assertEquals(
            UiText.Resource(R.string.project_details_tomorrow, listOf("08:05")),
            formatScheduledRunInstant(tomorrow, now, zone, Locale.US),
        )

        val withinWeek = Instant.parse("2026-06-14T16:45:00Z")
        assertEquals(
            UiText.Literal("Sun, 16:45"),
            formatScheduledRunInstant(withinWeek, now, zone, Locale.US),
        )

        val sameYear = Instant.parse("2026-08-20T07:15:00Z")
        assertEquals(
            UiText.Literal("Aug 20, 07:15"),
            formatScheduledRunInstant(sameYear, now, zone, Locale.US),
        )

        val nextYear = Instant.parse("2027-01-05T21:00:00Z")
        assertEquals(
            UiText.Literal("Jan 5, 2027, 21:00"),
            formatScheduledRunInstant(nextYear, now, zone, Locale.US),
        )
    }

    @Test
    fun loadsDiskAndScheduleConcurrentlyAndReactsToProjectAndScheduleUpdates() = runTest(dispatcher) {
        val projectFlow = MutableStateFlow(projectsState(Project("Alpha", "alpha")))
        val scheduleFlow = MutableStateFlow<ScheduleState>(ScheduleState.Loading)
        val diskGate = CompletableDeferred<Result<ProjectDiskSnapshot, String>>()
        val projects = mockk<ProjectChats> {
            every { state } returns projectFlow
            coEvery { initialize() } returns Result.Success(Unit)
        }
        val monitor = mockk<DeviceSystemMonitor> {
            coEvery { projectDisk("alpha") } coAnswers { diskGate.await() }
        }
        val schedules = mockk<ScheduleTasks> {
            every { state } returns scheduleFlow
            coEvery { tasks() } coAnswers {
                scheduleFlow.value = ScheduleState.Ready(emptyMap())
                Result.Success(emptyList())
            }
        }
        val model = ProjectDetailsViewModel(
            SavedStateHandle(mapOf("project-folder" to "alpha")),
            projects,
            monitor,
            schedules,
            mockAnalyticsTracker(),
        )
        store.put("details", model)

        assertEquals(
            ProjectDetailsUiState.Ready(
                name = "Alpha",
                diskUsage = ProjectDiskUsageState.Loading,
                nextScheduledRun = NextScheduledRunState.Loading,
            ),
            model.state.value,
        )

        runCurrent()
        assertEquals(
            ProjectDetailsUiState.Ready(
                name = "Alpha",
                diskUsage = ProjectDiskUsageState.Loading,
                nextScheduledRun = NextScheduledRunState.None,
            ),
            model.state.value,
        )

        val expectedRows = ProjectDiskUsageState.Loaded(
            listOf(
                ProjectDiskUsageRow(R.string.project_details_disk_folder, UiText.Resource(R.string.usage_mib, listOf("1", "5"))),
                ProjectDiskUsageRow(R.string.project_details_disk_session, UiText.Resource(R.string.usage_mib, listOf("2", "0"))),
                ProjectDiskUsageRow(R.string.project_details_disk_images, UiText.Resource(R.string.common_unavailable)),
            ),
        )
        diskGate.complete(
            Result.Success(
                ProjectDiskSnapshot(
                    folder = DiskReading.Used(1572864L),
                    session = DiskReading.Used(2097152L),
                    images = DiskReading.Unavailable,
                ),
            ),
        )
        runCurrent()
        assertEquals(
            ProjectDetailsUiState.Ready(
                name = "Alpha",
                diskUsage = expectedRows,
                nextScheduledRun = NextScheduledRunState.None,
            ),
            model.state.value,
        )

        val future = Instant.now().plusSeconds(3600)
        val scheduled = task("t1", "/projects/alpha", future.toString())
        scheduleFlow.value = ScheduleState.Ready(mapOf(scheduled.id to scheduled))
        runCurrent()
        assertEquals(
            ProjectDetailsUiState.Ready(
                name = "Alpha",
                diskUsage = expectedRows,
                nextScheduledRun = NextScheduledRunState.Scheduled(future),
            ),
            model.state.value,
        )

        scheduleFlow.value = ScheduleState.Failed("Schedule error")
        runCurrent()
        assertEquals(
            ProjectDetailsUiState.Ready(
                name = "Alpha",
                diskUsage = expectedRows,
                nextScheduledRun = NextScheduledRunState.Unavailable,
            ),
            model.state.value,
        )

        projectFlow.value = projectsState()
        runCurrent()
        assertEquals(ProjectDetailsUiState.Missing, model.state.value)
    }

    @Test
    fun reportsMissingProjectAndUnavailableDiskOnFailure() = runTest(dispatcher) {
        val projectFlow = MutableStateFlow(projectsState())
        val scheduleFlow = MutableStateFlow<ScheduleState>(ScheduleState.Ready(emptyMap()))
        val projects = mockk<ProjectChats> {
            every { state } returns projectFlow
            coEvery { initialize() } returns Result.Success(Unit)
        }
        val monitor = mockk<DeviceSystemMonitor> {
            coEvery { projectDisk("missing") } returns Result.Failure("Disk error")
            coEvery { projectDisk("alpha") } returns Result.Failure("Disk error")
        }
        val schedules = mockk<ScheduleTasks> {
            every { state } returns scheduleFlow
            coEvery { tasks() } returns Result.Success(emptyList())
        }
        val missingModel = ProjectDetailsViewModel(
            SavedStateHandle(mapOf("project-folder" to "missing")),
            projects,
            monitor,
            schedules,
            mockAnalyticsTracker(),
        )
        store.put("missing", missingModel)
        runCurrent()
        assertEquals(ProjectDetailsUiState.Missing, missingModel.state.value)

        projectFlow.value = projectsState(Project("Alpha", "alpha"))
        val failingModel = ProjectDetailsViewModel(
            SavedStateHandle(mapOf("project-folder" to "alpha")),
            projects,
            monitor,
            schedules,
            mockAnalyticsTracker(),
        )
        store.put("failing", failingModel)
        runCurrent()
        assertEquals(
            ProjectDetailsUiState.Ready(
                name = "Alpha",
                diskUsage = ProjectDiskUsageState.Loaded(
                    listOf(
                        ProjectDiskUsageRow(R.string.project_details_disk_folder, UiText.Resource(R.string.common_unavailable)),
                        ProjectDiskUsageRow(R.string.project_details_disk_session, UiText.Resource(R.string.common_unavailable)),
                        ProjectDiskUsageRow(R.string.project_details_disk_images, UiText.Resource(R.string.common_unavailable)),
                    ),
                ),
                nextScheduledRun = NextScheduledRunState.None,
            ),
            failingModel.state.value,
        )
    }

    @Test
    fun clearingViewModelStoreCancelsInFlightDiskLoad() = runTest(dispatcher) {
        val projectFlow = MutableStateFlow(projectsState(Project("Alpha", "alpha")))
        val scheduleFlow = MutableStateFlow<ScheduleState>(ScheduleState.Ready(emptyMap()))
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Result<ProjectDiskSnapshot, String>>()
        var diskCancelled = false
        val projects = mockk<ProjectChats> {
            every { state } returns projectFlow
            coEvery { initialize() } returns Result.Success(Unit)
        }
        val monitor = mockk<DeviceSystemMonitor> {
            coEvery { projectDisk("alpha") } coAnswers {
                started.complete(Unit)
                try {
                    gate.await()
                } catch (error: CancellationException) {
                    diskCancelled = true
                    throw error
                }
            }
        }
        val schedules = mockk<ScheduleTasks> {
            every { state } returns scheduleFlow
            coEvery { tasks() } returns Result.Success(emptyList())
        }
        val model = ProjectDetailsViewModel(
            SavedStateHandle(mapOf("project-folder" to "alpha")),
            projects,
            monitor,
            schedules,
            mockAnalyticsTracker(),
        )
        store.put("cancel", model)
        runCurrent()
        started.await()

        store.clear()
        runCurrent()

        assertTrue(diskCancelled)
        assertEquals(
            ProjectDetailsUiState.Ready(
                name = "Alpha",
                diskUsage = ProjectDiskUsageState.Loading,
                nextScheduledRun = NextScheduledRunState.None,
            ),
            model.state.value,
        )
    }

    @Test
    fun deleteDelegatesToProjectChats() = runTest(dispatcher) {
        val projects = mockk<ProjectChats> {
            every { state } returns MutableStateFlow(projectsState(Project("Alpha", "alpha")))
            coEvery { initialize() } returns Result.Success(Unit)
            coEvery { delete("alpha") } returns Result.Failure("Unknown project.")
        }
        val monitor = mockk<DeviceSystemMonitor> {
            coEvery { projectDisk("alpha") } returns Result.Success(
                ProjectDiskSnapshot(DiskReading.Used(0L), DiskReading.Used(0L), DiskReading.Used(0L)),
            )
        }
        val schedules = mockk<ScheduleTasks> {
            every { state } returns MutableStateFlow(ScheduleState.Ready(emptyMap()))
            coEvery { tasks() } returns Result.Success(emptyList())
        }
        val model = ProjectDetailsViewModel(
            SavedStateHandle(mapOf("project-folder" to "alpha")),
            projects,
            monitor,
            schedules,
            mockAnalyticsTracker(),
        )
        store.put("delete", model)

        assertEquals("Unknown project.", model.delete().assertFailure())
        coEvery { projects.delete("alpha") } returns Result.Success(Unit)
        model.delete().assertSuccess()
        assertEquals(ProjectDetailsUiState.Deleted, model.state.value)
        coVerify(exactly = 2) { projects.delete("alpha") }
    }
}
