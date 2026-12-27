package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.stateful.search.SearchPreferences

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.resolve

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.monitor.DiskReading
import com.zoffl.android.bot.gateway.monitor.ProjectDiskSnapshot
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.ui.projectdetails.formatScheduledRunInstant
import com.zoffl.android.bot.TestApp as App
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.zoffl.android.bot.gateway.settings.BackupConnection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class MainScreenTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun startsWithOpenChatAndProjectsEvenWhenAProjectIsSelected() {
        val project = Project("First project", "first")
        val second = Project("Second project", "second")
        var projects by mutableStateOf(ProjectsState(listOf(project, second), project.folder))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()), projects = projects)),
                onSend = {},
                onSelectProject = onSelectProject@{
                    projects = projects.copy(selectedFolder = it)
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        val chat = compose.onNodeWithText("Open chat").assertIsDisplayed()
        val row = compose.onNodeWithText("First project").assertIsDisplayed()
        assertTrue(chat.fetchSemanticsNode().boundsInRoot.bottom <= row.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("Second project").assertIsDisplayed()
        compose.onNodeWithText("Projects").assertDoesNotExist()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Chat").assertDoesNotExist()
        compose.onNodeWithText("Providers and models").assertIsDisplayed()
        compose.onNodeWithContentDescription("Menu").assertDoesNotExist()
        pressBack()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.onNodeWithText("Project mode").assertDoesNotExist()
        compose.runOnIdle { assertNull(projects.selectedFolder) }
    }

    @Test
    fun reopeningTheSameChatKeepsItsUnsentDraft() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()))),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()
        compose.onRoot().performTouchInput { swipeRight() }
        compose.onNodeWithText("Settings").assertDoesNotExist()
        compose.onNodeWithText("Chat").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("Unsent prompt")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed().performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("Unsent prompt")
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun projectOpensFromMainAndProjectsAreAbsentFromSettings() {
        val project = Project("First project", "first")
        var projects by mutableStateOf(ProjectsState(listOf(project)))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()), projects = projects)),
                onSend = {},
                onSelectProject = onSelectProject@{
                    projects = projects.copy(selectedFolder = it)
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("New project").assertDoesNotExist()
        compose.onNodeWithText("First project").assertDoesNotExist()
        pressBack()
        compose.onNodeWithText("First project").performClick()
        compose.onNodeWithText("First project").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()
        compose.onRoot().performTouchInput { swipeRight() }
        compose.onNodeWithText("Settings").assertDoesNotExist()
        compose.onNodeWithText("Chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun settingsReturnsToMainWithToolbarAndSystemBack() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(authenticatedModelCatalog()) },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Device control").performClick()
        compose.onNodeWithText("Android debugging").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Connection").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun settingsPageSurvivesRestorationAndBackReturnsHome() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()))),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(authenticatedModelCatalog()) },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Add provider").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Connection").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun projectEntriesAreIndependentAndTheCurrentDraftSurvivesRestoration() {
        val first = Project("First project", "first")
        val second = Project("Second project", "second")
        var projects by mutableStateOf(ProjectsState(listOf(first, second)))
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()), projects = projects)),
                onSend = {},
                onSelectProject = onSelectProject@{
                    projects = projects.copy(selectedFolder = it)
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithText("First project").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("First draft")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Second project").performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString(""))).performTextInput("Second draft")
        val selectedProjects = projects
        compose.runOnIdle { projects = ProjectsState() }
        compose.waitForIdle()
        compose.runOnIdle { projects = selectedProjects }
        compose.onNode(hasSetTextAction()).assertTextEquals("Second draft")
        compose.runOnIdle { projects = ProjectsState() }
        compose.waitForIdle()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { projects = selectedProjects }
        compose.onNodeWithText("Second project").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertTextEquals("Second draft")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("First project").performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("First draft")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
            .performTextInput("General draft")
        pressBack()
        compose.onNodeWithText("Second project").performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("Second draft")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("General draft")
    }

    @Test
    fun failedProjectSelectionShowsItsOwnErrorAndCanBeRetried() {
        val project = Project("First project", "first")
        var projects by mutableStateOf(ProjectsState(listOf(project)))
        var fail = true
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()), projects = projects)),
                onSend = {},
                onSelectProject = onSelectProject@{
                    if (fail) return@onSelectProject Result.Failure("Could not open the project.")
                    projects = projects.copy(selectedFolder = it)
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithText("First project").performClick()
        compose.onNodeWithText("Could not open the project.").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { fail = false }
        compose.onNodeWithText("First project").performClick()
        compose.onNodeWithText("First project").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.onNodeWithText("Could not open the project.").assertDoesNotExist()
    }

    @Test
    fun longPressProjectOpensSheetWithDetailsAndConfirmsDeleteWithoutClosingSheet() {
        val first = Project("First project", "first")
        val second = Project("Second project", "second")
        var projects by mutableStateOf(ProjectsState(listOf(first, second)))
        val nextRun = Instant.now().plusSeconds(3600)
        val task = ScheduledTask(
            id = "task-1",
            schedule = TaskSchedule.At(nextRun.toString()),
            action = TaskAction.Pi("Check status"),
            cwd = "/projects/first",
            generation = "gen-1",
            requestId = "req-1",
            nextRunAt = nextRun.toString(),
        )
        val expectedSchedule = formatScheduledRunInstant(nextRun, Instant.now(), ZoneId.systemDefault(), Locale.getDefault())
            .resolve(InstrumentationRegistry.getInstrumentation().targetContext)
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()), projects = projects)),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
                loadProjectDisk = { folder ->
                    if (folder == "first") {
                        Result.Success(
                            ProjectDiskSnapshot(
                                folder = DiskReading.Used(1572864L),
                                session = DiskReading.Used(2097152L),
                                images = DiskReading.Used(524288L),
                            ),
                        )
                    } else {
                        Result.Success(ProjectDiskSnapshot(DiskReading.Used(0L), DiskReading.Used(0L), DiskReading.Used(0L)))
                    }
                },
                loadScheduledTasks = { Result.Success(listOf(task)) },
                onDeleteProject = { folder ->
                    projects = projects.copy(projects = projects.projects.filterNot { it.folder == folder })
                    Result.Success(Unit)
                },
            )
        }

        compose.onNodeWithText("Open chat").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))

        compose.onNodeWithText("First project").performTouchInput { longClick() }
        compose.onNodeWithText("first").assertDoesNotExist()
        compose.onNodeWithText("Details").assertDoesNotExist()
        compose.onNodeWithText("Disk usage").assertIsDisplayed()
        compose.onNodeWithText("Folder").assertIsDisplayed()
        compose.onNodeWithText("1.5 MiB").assertIsDisplayed()
        compose.onNodeWithText("Session").assertIsDisplayed()
        compose.onNodeWithText("2.0 MiB").assertIsDisplayed()
        compose.onNodeWithText("Images").assertIsDisplayed()
        compose.onNodeWithText("0.5 MiB").assertIsDisplayed()
        compose.onNodeWithText("Next scheduled run").assertIsDisplayed()
        compose.onNodeWithText(expectedSchedule).assertIsDisplayed()

        compose.onNodeWithContentDescription("Delete project").performClick()
        compose.onNodeWithText("Delete First project?").assertIsDisplayed()
        compose.onNodeWithText("Disk usage").assertIsDisplayed()
        compose.onNodeWithText("1.5 MiB").assertIsDisplayed()

        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Delete First project?").assertDoesNotExist()
        compose.onNodeWithText("Disk usage").assertIsDisplayed()
        compose.onNodeWithText("1.5 MiB").assertIsDisplayed()
        compose.onNodeWithText("2.0 MiB").assertIsDisplayed()
        compose.onNodeWithText("0.5 MiB").assertIsDisplayed()

        compose.onNodeWithContentDescription("Delete project").performClick()
        compose.onNodeWithText("Delete First project?").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()

        compose.onNodeWithText("Delete First project?").assertDoesNotExist()
        compose.onNodeWithText("Disk usage").assertDoesNotExist()
        compose.onNodeWithText("First project").assertDoesNotExist()
        compose.onNodeWithText("Second project").assertIsDisplayed()
    }
}
