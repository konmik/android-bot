package com.zoffl.mybot

import com.zoffl.mybot.search.SearchPreferences

import com.zoffl.mybot.result.Result

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.TestApp as App
import com.zoffl.mybot.ChatTestScreen as ChatScreen
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import com.zoffl.mybot.settings.ProviderCatalog

class AppRecoveryTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun projectCreationRequiresBothFieldsAndCancelDiscardsTheDraft() {
        var creates = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog())),
                onSend = {},
                onCreateProject = onCreateProject@{ _, _ ->
                    creates++
                    Result.Success("created")
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithText("Project name").performTextInput("Named project")
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithText("Folder name").performTextInput("   ")
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithText("Folder name").performTextReplacement("project-folder")
        compose.onNodeWithText("Create").assertIsEnabled()
        compose.onNodeWithText("Project name").performTextReplacement(" ")
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithText("Project name").performTextInput("Another project")
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(0, creates) }
    }

    @Test
    fun projectCreationFailurePreservesFieldsAndRetryBlocksDuplicateSubmissions() {
        val created = CompletableDeferred<String>()
        val projects = mutableStateOf(ProjectsState())
        val submissions = mutableListOf<Pair<String, String>>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog(), projects = projects.value)),
                onSend = {},
                onCreateProject = onCreateProject@{ name, folder ->
                    Result.Success(run {
                        submissions.add(name to folder)
                        if (submissions.size == 1) return@onCreateProject Result.Failure("Could not create the project.")
                        val id = created.await()
                        projects.value = ProjectsState(listOf(Project(id, name, folder, "created-session")), id)
                        id
                    })
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNodeWithText("Project name").performTextInput("New workspace")
        compose.onNodeWithText("Folder name").performTextInput("workspace")
        compose.onNodeWithText("Create").performClick()
        compose.onNodeWithText("Could not create the project.").assertIsDisplayed()
        compose.onNodeWithText("Project name").assertTextContains("New workspace")
        compose.onNodeWithText("Folder name").assertTextContains("workspace")
        compose.onNodeWithText("Create").assertIsEnabled().performClick()
        for (label in listOf("Project name", "Folder name", "Create", "Cancel")) {
            compose.onNodeWithText(label).assertIsNotEnabled()
        }
        compose.runOnIdle {
            assertEquals(listOf("New workspace" to "workspace", "New workspace" to "workspace"), submissions)
            created.complete("workspace-id")
        }
        compose.onNodeWithText("New workspace").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertExists()
        compose.onNodeWithText("Could not create the project.").assertDoesNotExist()
    }

    @Test
    fun selectingChatOwnsItsLoadingAndFailureAndCanBeRetried() {
        val selection = CompletableDeferred<Unit>()
        var selections = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog(), projects = ProjectsState(listOf(Project("project", "Existing project", "existing", "session"))))),
                onSend = {},
                onSelectProject = onSelectProject@{
                    selections++
                    if (selections == 1) {
                        selection.await()
                        return@onSelectProject Result.Failure("Could not open the project.")
                    }
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithTag("loading-layer").assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithText("Existing project").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
        compose.onNodeWithText("Create").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, selections)
            selection.complete(Unit)
        }
        compose.onNodeWithText("Could not open the project.").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("Send").assertExists()
        compose.onNodeWithText("Could not open the project.").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, selections) }
    }

    @Test
    fun settingsLoadFailuresShowSafeErrorsAndAllowRetry() {
        var loads = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadProviders = loadProviders@{
                    Result.Success(run {
                        loads++
                        if (loads == 1) return@loadProviders Result.Failure("Pi settings could not be read.")
                        ProviderCatalog()
                    })
                },
                loadBackup = { Result.Failure("private-backup-password") },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Could not load the backup settings.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("private-backup-password", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("Pi settings could not be read.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Retry").performScrollTo().performClick()
        compose.onNodeWithText("Add provider").assertIsEnabled()
        compose.runOnIdle { assertEquals(2, loads) }
    }

    @Test
    fun backupSettingsSaveFailurePreservesDraftAndCanBeRetried() {
        val original = BackupConnection("backup.example.com", "22", "user", "password", "/backups")
        var connection = original
        val saving = CompletableDeferred<Unit>()
        val saves = mutableListOf<BackupConnection>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready))),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(connection) },
                saveBackup = saveBackup@{
                    saves.add(it)
                    if (saves.size == 1) return@saveBackup Result.Failure("private-password")
                    saving.await()
                    connection = it
                    Result.Success(Unit)
                },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("Backup folder").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("/new-backups")
        closeSoftKeyboard()
        compose.onNodeWithText("OK").performClick()
        compose.onNodeWithText("Save backup").performScrollTo().performClick()
        compose.onNodeWithText("Could not save the backup settings. Try again.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("private-password", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Backup folder").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("/new-backups")))
        closeSoftKeyboard()
        compose.onNodeWithText("OK").performClick()
        compose.onNodeWithText("Save backup").performScrollTo().assertIsEnabled().performClick()
        for (label in listOf("Backup host", "Backup port", "Backup username", "Backup password", "Backup folder", "Save backup")) {
            compose.onNodeWithText(label).performScrollTo().assertIsNotEnabled()
        }
        compose.runOnIdle {
            assertEquals(listOf(original.copy(folder = "/new-backups"), original.copy(folder = "/new-backups")), saves)
            saving.complete(Unit)
        }
        compose.onNodeWithText("Connection").performScrollTo().performClick()
        compose.onNodeWithText("/new-backups").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun failedChatDisablesSendingAndPreservesDraftUntilRecovery() {
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready))
        val sent = mutableListOf<String>()
        compose.setContent { ChatScreen(state.value, sent::add, notice = "Session restored.") }
        compose.onNodeWithText("Session restored.").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("Keep this draft")
        compose.runOnIdle { state.value = state.value.copy(phase = ChatPhase.Failed, error = "Session stopped.") }
        compose.onNodeWithText("Session stopped.").assertIsDisplayed()
        compose.onNodeWithText("Keep this draft").assertIsNotEnabled().assertTextEquals("Keep this draft")
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(emptyList<String>(), sent)
            state.value = state.value.copy(phase = ChatPhase.Ready, error = null)
        }
        compose.onNodeWithText("Session stopped.").assertDoesNotExist()
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("Keep this draft"), sent) }
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
    }

    @Test
    fun clearingChatFailureShowsNoticeAndRetryRemovesIt() {
        var clears = 0
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready, sessionId = "original-session",
            messages = listOf(ChatMessage(ChatRole.User, "Previous conversation"))))
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = state.value, deviceControlConnected = true, credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog())),
                onSend = {},
                onClearProject = onClearProject@{
                    clears++
                                    if (clears == 1) return@onClearProject Result.Failure("Could not reset the chat.")
                                    state.value = ChatState(phase = ChatPhase.Ready, sessionId = "new-session")
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Draft to clear")
        closeSoftKeyboard()
        compose.onNodeWithText("New").performClick()
        compose.onNodeWithText("Could not reset the chat.").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertTextEquals("Draft to clear")
        compose.onNodeWithText("Previous conversation").assertIsDisplayed()
        compose.onNodeWithText("New").assertIsEnabled().performClick()
        compose.onNodeWithText("Could not reset the chat.").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
        compose.onNodeWithText("Previous conversation").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, clears) }
    }
}
