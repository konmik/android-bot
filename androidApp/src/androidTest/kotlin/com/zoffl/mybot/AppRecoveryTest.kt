package com.zoffl.mybot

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
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.ui.chat.ChatScreen
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AppRecoveryTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun projectCreationRequiresBothFieldsAndCancelDiscardsTheDraft() {
        var creates = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {},
                onCreateProject = { _, _ -> creates++; "created" })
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
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {}, projects = projects.value,
                onCreateProject = { name, folder ->
                    submissions.add(name to folder)
                    if (submissions.size == 1) throw IllegalStateException()
                    val id = created.await()
                    projects.value = ProjectsState(listOf(Project(id, name, folder, "created-session")), id)
                    id
                })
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
    fun selectingChatBlocksOtherProjectActionsUntilItFailsAndCanBeRetried() {
        val selection = CompletableDeferred<Unit>()
        var selections = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {},
                projects = ProjectsState(listOf(Project("project", "Existing project", "existing", "session"))),
                onSelectProject = {
                    selections++
                    if (selections == 1) {
                        selection.await()
                        throw IllegalStateException()
                    }
                })
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Open chat").assertIsNotEnabled()
        compose.onNodeWithText("Existing project").assertIsNotEnabled()
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNodeWithText("Create").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, selections)
            selection.complete(Unit)
        }
        compose.onNodeWithText("Could not open the project.").assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("Send").assertExists()
        compose.onNodeWithText("Could not open the project.").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, selections) }
    }

    @Test
    fun settingsLoadFailuresShowSafeErrorsAndAllowNewValues() {
        var savedKey = ""
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { error("private-key-path") }, { savedKey = it },
                loadBackup = { error("private-backup-password") })
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Could not load the API key.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Could not load the backup settings.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("private-key-path", substring = true).assertDoesNotExist()
        compose.onNodeWithText("private-backup-password", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Backup host").performScrollTo().performTextInput("backup.example.com")
        compose.onNodeWithText("Could not load the backup settings.").assertDoesNotExist()
        compose.onNodeWithText("API key").performScrollTo().performTextInput("replacement-key")
        compose.onNodeWithText("Could not load the API key.").assertDoesNotExist()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.onNodeWithText("API key saved.").assertIsDisplayed()
        compose.runOnIdle { assertEquals("replacement-key", savedKey) }
    }

    @Test
    fun settingsWaitForLoadingAndKeySavingBeforeEnablingControls() {
        val loaded = CompletableDeferred<String>()
        val saved = CompletableDeferred<Unit>()
        var saves = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { loaded.await() }, {
                assertEquals("loaded-key", it)
                saves++
                saved.await()
            })
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Settings").performClick()
        for (label in listOf("API key", "Save", "Cancel")) {
            compose.onNodeWithText(label).performScrollTo().assertIsNotEnabled()
        }
        compose.runOnIdle { loaded.complete("loaded-key") }
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        for (label in listOf("API key", "Save", "Cancel", "Save backup", "Back up now")) {
            compose.onNodeWithText(label).performScrollTo().assertIsNotEnabled()
        }
        compose.onNodeWithContentDescription("Back").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, saves)
            saved.complete(Unit)
        }
        compose.onNodeWithText("API key saved.").assertIsDisplayed()
    }

    @Test
    fun backupSettingsSaveFailurePreservesDraftAndCanBeRetried() {
        val original = BackupConnection("backup.example.com", "22", "user", "password", "/backups")
        val saving = CompletableDeferred<Unit>()
        val saves = mutableListOf<BackupConnection>()
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {}, loadBackup = { original },
                saveBackup = {
                    saves.add(it)
                    if (saves.size == 1) error("private-password")
                    saving.await()
                })
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Backup folder").performScrollTo().performTextReplacement("/new-backups")
        compose.onNodeWithText("Save backup").performScrollTo().performClick()
        compose.onNodeWithText("Could not save the backup settings. Try again.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("private-password", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Backup folder").performScrollTo().assertTextContains("/new-backups")
        compose.onNodeWithText("Save backup").performScrollTo().assertIsEnabled().performClick()
        for (label in listOf("Backup host", "Backup port", "Backup username", "Backup password", "Backup folder", "Save backup")) {
            compose.onNodeWithText(label).performScrollTo().assertIsNotEnabled()
        }
        compose.runOnIdle {
            assertEquals(listOf(original.copy(folder = "/new-backups"), original.copy(folder = "/new-backups")), saves)
            saving.complete(Unit)
        }
        compose.onNodeWithText("Backup settings saved.").assertIsDisplayed()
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
            App(state.value, {}, { "" }, {}, onClearProject = {
                clears++
                if (clears == 1) error("Could not reset the chat.")
                state.value = ChatState(phase = ChatPhase.Ready, sessionId = "new-session")
            })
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
