package com.zoffl.android.bot

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskRun
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.util.Result
import org.junit.Rule
import org.junit.Test

class ScheduleSettingsTest {
    @get:Rule val compose = createComposeRule()

    private val runningTask = ScheduledTask(
        id = "running-1",
        name = "Morning briefing",
        schedule = TaskSchedule.Cron("0 8 * * *", "America/New_York"),
        action = TaskAction.Pi("Summarize my morning messages"),
        cwd = "/projects/daily",
        generation = "g1",
        requestId = "r1",
        status = "running",
        nextRunAt = "2030-06-02T08:00:00Z",
        lastRun = TaskRun("run-1", "2030-06-01T08:00:00Z", "2030-06-01T08:00:01Z", status = "running"),
    )

    private val upcomingShellTask = ScheduledTask(
        id = "upcoming-1",
        name = "Sync notes",
        schedule = TaskSchedule.Cron("*/15 * * * *", "UTC"),
        action = TaskAction.Shell("rsync -av /workspace/notes secret@host:/bak"),
        cwd = "/workspace",
        generation = "g2",
        requestId = "r2",
        status = "scheduled",
        nextRunAt = "2030-06-01T08:15:00Z",
    )

    private val pastTask = ScheduledTask(
        id = "past-1",
        name = "Weekly archive",
        schedule = TaskSchedule.At("2030-05-25T12:00:00Z"),
        action = TaskAction.Pi("Archive finished notes"),
        cwd = "/projects/daily",
        generation = "g3",
        requestId = "r3",
        status = "failed",
        nextRunAt = null,
        lastRun = TaskRun(
            id = "run-2",
            due = "2030-05-25T12:00:00Z",
            startedAt = "2030-05-25T12:00:01Z",
            status = "failed",
            error = "Exit code 255 /workspace/secret",
        ),
    )

    @Test
    fun settingsHomeNavigatesToScheduleExpandsDetailsCancelsAndOpensHistory() {
        compose.setContent {
            App(
                components = rememberComponents(
                    TestComponentState(
                        projects = ProjectsState(projects = listOf(Project("Daily Assistant", "daily"))),
                        chat = ChatState.Ready(),
                    ),
                ),
                onSend = {},
                loadProviders = { Result.Success(ProviderCatalog()) },
                loadBackup = { Result.Success(BackupConnection()) },
                loadScheduledTasks = { Result.Success(listOf(runningTask, upcomingShellTask, pastTask)) },
                initialDestination = Destination.Settings(SettingsDestination.Home()),
            )
        }

        compose.onNodeWithText("Automation").assertIsDisplayed()
        compose.onNodeWithText("Schedule").assertIsDisplayed()
        compose.onNodeWithText("2 active").assertIsDisplayed()
        compose.onNodeWithText("Schedule").performClick()

        compose.onNodeWithText("Running now").assertIsDisplayed()
        compose.onNodeWithText("Morning briefing").assertIsDisplayed()
        compose.onNodeWithText("Upcoming").assertIsDisplayed()
        compose.onNodeWithText("Sync notes").assertIsDisplayed()

        compose.onNodeWithContentDescription("Show details for Sync notes").performClick()
        compose.onNodeWithText("Every 15 minutes").assertIsDisplayed()
        compose.onNodeWithText("Runs a saved action on this device.").assertIsDisplayed()
        compose.onNodeWithText("*/15 * * * *", substring = true).assertDoesNotExist()
        compose.onNodeWithText("rsync", substring = true).assertDoesNotExist()
        compose.onNodeWithText("/workspace", substring = true).assertDoesNotExist()

        compose.onNodeWithText("Cancel schedule").performClick()
        compose.onNodeWithText("Cancel schedule?").assertIsDisplayed()
        compose.onNodeWithText("This stops future runs for Sync notes.").assertIsDisplayed()
        compose.onNode(hasText("Cancel schedule") and hasAnyAncestor(isDialog())).performClick()

        compose.onNodeWithText("Sync notes").assertDoesNotExist()
        compose.onNodeWithText("History").performClick()

        compose.onNodeWithText("Past tasks").assertIsDisplayed()
        compose.onAllNodesWithText("Weekly archive").assertCountEquals(2)
        compose.onAllNodesWithText("Weekly archive").onFirst().assertIsDisplayed()
        compose.onNodeWithText("Recent runs").assertIsDisplayed()
        compose.onNodeWithText("Exit code 255", substring = true).assertDoesNotExist()

        compose.onNodeWithContentDescription("Show details for Weekly archive").performClick()
        compose.onNodeWithText("Daily Assistant").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete task?").assertIsDisplayed()
        compose.onNode(hasText("Delete") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Weekly archive").assertDoesNotExist()

        pressBack()
        compose.onNodeWithText("Morning briefing").assertIsDisplayed()
    }
}
