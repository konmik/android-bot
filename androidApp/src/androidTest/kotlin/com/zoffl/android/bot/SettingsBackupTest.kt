package com.zoffl.android.bot

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.espresso.Espresso.pressBack
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import com.zoffl.android.bot.ui.settings.backupconnection.BackupConnectionScreen
import com.zoffl.android.bot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsBackupTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun remountingConnectionDiscardsUnsavedEditsAndKeepsLoadedConnection() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        val settingsState = MutableStateFlow<BackupSettingsState>(BackupSettingsState.Unloaded)
        val store = mockk<BackupSettings> {
            every { state } returns settingsState
            coEvery { load() } answers {
                settingsState.value = BackupSettingsState.Loaded(original)
                Result.Success(original)
            }
            coEvery { save(any()) } returns Result.Success(Unit)
        }
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            val model = viewModel {
                BackupConnectionViewModel(store)
            }
            MaterialTheme {
                BackupConnectionScreen(
                    onBack = {}, model = model)
            }
        }
        compose.openBackupField("Backup host").performTextReplacement("unfinished.example.com")
        restoration.emulateSavedInstanceStateRestore()
        compose.assertBackupField("Backup host", original.host)
    }

    @Test
    fun cancelAndSystemBackDiscardBackupDrafts() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        var saves = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(original) },
                saveBackup = saveBackup@{
                    saves++
                    Result.Success(Unit)
                },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Connection").performClick()
        compose.editBackupField("Backup host", "cancelled.example.com")
        closeSoftKeyboard()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.onNodeWithText("saved.example.com").assertIsDisplayed()
        compose.onNodeWithText("Connection").performClick()
        compose.assertBackupField("Backup host", original.host)
        compose.editBackupField("Backup host", "discarded.example.com")
        closeSoftKeyboard()
        pressBack()
        compose.onNodeWithText("Connections").assertIsDisplayed()
        compose.onNodeWithText("Connection").performClick()
        compose.assertBackupField("Backup host", original.host)
        compose.runOnIdle { assertEquals(0, saves) }
    }

    @Test
    fun cancellingAFieldEditKeepsTheBackupDraft() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        var saved: BackupConnection? = null
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(original) },
                saveBackup = saveBackup@{
                    saved = it
                    Result.Success(Unit)
                },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Connection").performClick()
        compose.editBackupField("Backup host", "draft.example.com")
        compose.openBackupField("Backup host").performTextReplacement("cancelled.example.com")
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.assertBackupField("Backup host", "draft.example.com")
        compose.openBackupField("Backup username").performTextReplacement("discarded-user")
        closeSoftKeyboard()
        pressBack()
        compose.assertBackupField("Backup username", original.username)
        compose.onNodeWithText("Save").performScrollTo().assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        compose.runOnIdle { assertEquals(original.copy(host = "draft.example.com"), saved) }
    }

    @Test
    fun backupIsSavedWithoutAnApiKeyAndLoadedAgain() {
        var saved = BackupConnection()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(saved) },
                saveBackup = saveBackup@{
                    saved = it
                    Result.Success(Unit)
                },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("FTP").assertDoesNotExist()
        compose.onNodeWithText("SFTP").assertDoesNotExist()
        compose.assertBackupField("Backup port", "22")
        for ((label, value) in listOf("Backup host" to "backup.example.com", "Backup port" to "2022",
            "Backup username" to "test-user", "Backup password" to "test-password", "Backup folder" to "/backups")) {
            compose.editBackupField(label, value)
        }
        compose.onNodeWithText("test-password", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.onNodeWithText("backup.example.com").assertExists()
        compose.runOnIdle {
            assertEquals(BackupConnection("backup.example.com", "2022", "test-user", "test-password", "/backups"), saved)
        }
        compose.onNodeWithText("Connection").performClick()
        compose.assertBackupField("Backup host", "backup.example.com")
        compose.assertBackupField("Backup password", "test-password")
        compose.onNodeWithText("test-password", substring = true).assertDoesNotExist()
    }

    @Test
    fun anUnwiredBackupSaverCannotReportSavedSettings() {
        val original = BackupConnection("saved.example.com", "22", "user", "password", "/backups")
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(original) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Connection").performClick()
        compose.editBackupField("Backup host", "changed.example.com")
        closeSoftKeyboard()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.onNodeWithText("Could not save the backup settings. Try again.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Backup settings saved.").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("saved.example.com").assertIsDisplayed()
    }

    @Test
    fun invalidBackupAndCancelledChangesDoNotOverwriteSavedConnection() {
        val original = BackupConnection("backup.example.com", "21", "test-user", "test-password", "/backups")
        var saves = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(original) },
                saveBackup = saveBackup@{
                    saves++
                    Result.Success(Unit)
                },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Connection").performClick()
        for ((label, invalid, valid, error) in listOf(
            listOf("Backup host", "", original.host, "Enter a valid backup host."),
            listOf("Backup port", "65536", original.port, "Enter a backup port between 1 and 65535."),
            listOf("Backup username", "", original.username, "Enter a backup username."),
            listOf("Backup password", "", original.password, "Enter a backup password."),
            listOf("Backup folder", "relative", original.folder, "Enter a backup folder path starting with /."),
        )) {
            compose.editBackupField(label, invalid)
            closeSoftKeyboard()
            compose.onNodeWithText("Save").performScrollTo().performClick()
            compose.onNodeWithText(error).performScrollTo().assertExists()
            compose.runOnIdle { assertEquals(0, saves) }
            compose.editBackupField(label, valid)
        }
        compose.editBackupField("Backup host", "discarded.example.com")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").performClick()
        compose.assertBackupField("Backup host", original.host)
        compose.runOnIdle { assertEquals(0, saves) }
    }

    @Test
    fun backupCompletesWhileChatStartsOrResponds() {
        val state = mutableStateOf<ChatState>(ChatState.Starting())
        var backups = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = state.value)),
                onSend = {},
                onBackup = onBackup@{
                    backups++
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection("saved.example.com", "22", "user", "password", "/backups")) },
            )
        }
        compose.openSettings()
        for ((index, nextState) in listOf(ChatState.Starting(), ChatState.Responding()).withIndex()) {
            compose.runOnIdle { state.value = nextState }
            compose.onNodeWithText("Back up now").performScrollTo().performClick()
            compose.onNodeWithText("Backup saved as backup-${index + 1}.zip.")
                .performScrollTo().assertExists()
            compose.runOnIdle { assertEquals(index + 1, backups) }
        }
    }

    @Test
    fun backupRunsWithoutSavingDraftsAndKeepsSettingsOpen() {
        var backups = 0
        var saves = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(BackupConnection("saved.example.com", "21", "user", "password", "/backups")) },
                saveBackup = saveBackup@{
                    saves++
                    Result.Success(Unit)
                },
                onBackup = onBackup@{
                    backups++
                    Result.Success(Unit)
                },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Connection").performClick()
        compose.editBackupField("Backup host", "")
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Backup saved as backup-1.zip.").performScrollTo().assertExists()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Connection").performClick()
        compose.assertBackupField("Backup host", "saved.example.com")
        compose.runOnIdle {
            assertEquals(1, backups)
            assertEquals(0, saves)
        }
    }

    @Test
    fun failedBackupShowsASafeErrorAndCanBeRetried() {
        var backups = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                onBackup = onBackup@{
                    backups++
                    if (backups == 1) Result.Failure("secret-password") else Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection(host = "saved.example.com", username = "user", password = "fixture")) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Could not complete the backup. Check the saved connection and try again.")
            .performScrollTo().assertExists()
        compose.onNodeWithText("secret-password", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("Backup saved as backup-2.zip.").performScrollTo().assertExists()
        compose.runOnIdle { assertEquals(2, backups) }
    }

    @Test
    fun missingBackupConnectionShowsSetupFeedbackAtTheAction() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState()),
                onSend = {},
                loadBackup = { Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Open Connection to set up backups.").assertIsDisplayed()
        compose.onNodeWithText("Back up now").assertIsEnabled()
    }

    @Test
    fun backupDisablesSettingsAndBackUntilItFinishes() {
        val result = CompletableDeferred<Unit>()
        var backups = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                onBackup = onBackup@{
                    backups++
                    result.await()
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection("saved.example.com", "22", "user", "password", "/backups")) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsNotEnabled()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        for (label in listOf("Providers and models", "Device control", "Connection")) {
            compose.onNode(hasText(label) and hasClickAction()).performScrollTo().assertIsNotEnabled()
        }
        compose.onNodeWithContentDescription("Back").assertIsNotEnabled()
        pressBack()
        compose.onNodeWithText("Back up now").assertIsNotEnabled()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, backups)
            result.complete(Unit)
        }
        compose.onNodeWithText("Backup saved as backup-1.zip.").performScrollTo().assertExists()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled()
        compose.onNodeWithContentDescription("Back").assertIsEnabled()
    }
}
