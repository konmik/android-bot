package com.zoffl.mybot

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.settings.BackupConnection
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsTest {
    @get:Rule
    val compose = createComposeRule()

    private fun openSettings() {
        if (compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithContentDescription("Back").performClick()
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.waitForIdle()
    }

    @Test
    fun settingsStartsLoadingBeforeTheDrawerFinishesClosing() {
        var loads = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { loads++; "" }, {})
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("Settings").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { assertEquals(1, loads) }
            compose.onNodeWithContentDescription("Back").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun cancelAndBackPreservePromptAndDiscardKeyChanges() {
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "saved-key" }, {},
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) })
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Unsent prompt")
        openSettings()
        compose.onNodeWithText("API key").performScrollTo().performTextReplacement("discarded-key")
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("Unsent prompt")
        openSettings()
        compose.onNodeWithText("API key").performScrollTo().assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("saved-key")))
        closeSoftKeyboard()
        pressBack()
        compose.onNodeWithContentDescription("Menu").performClick()
        pressBack()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("Unsent prompt")
    }

    @Test
    fun keyIsMaskedValidatedSavedAndLoadedAgain() {
        var saved = ""
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { saved }, { saved = it })
        }
        openSettings()
        val editor = compose.onNodeWithText("API key")
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        for (invalid in listOf("", "has space", "!command", "\$ENV")) {
            editor.performTextReplacement(invalid)
            closeSoftKeyboard()
            compose.onNodeWithText("Save").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
            compose.onNodeWithText("Enter a valid API key.").assertExists()
            compose.runOnIdle { assertEquals("", saved) }
        }
        editor.performTextReplacement("  new-key  ")
        closeSoftKeyboard()
        compose.onNodeWithText("Save").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithText("API key saved.").assertExists()
        compose.runOnIdle { assertEquals("new-key", saved) }
        openSettings()
        compose.onNodeWithText("API key").assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("new-key")))
    }

    @Test
    fun saveFailureKeepsTheDraftAndShowsSafeError() {
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, { error("secret-key") })
        }
        openSettings()
        compose.onNodeWithText("API key").performTextInput("new-key")
        closeSoftKeyboard()
        compose.onNodeWithText("Save").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithText("Could not save the API key. Try again.").assertExists()
        compose.onNodeWithText("API key").assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("new-key")))
    }

    @Test
    fun backupIsSavedWithoutAnApiKeyAndLoadedAgain() {
        var saved = BackupConnection()
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, { error("API key must not be saved") },
                loadBackup = { saved }, saveBackup = { saved = it })
        }
        openSettings()
        compose.onNodeWithText("FTP").assertDoesNotExist()
        compose.onNodeWithText("SFTP").assertDoesNotExist()
        compose.onNodeWithText("Backup port").performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("22")))
        for ((label, value) in listOf("Backup host" to "backup.example.com", "Backup port" to "2022",
            "Backup username" to "test-user", "Backup password" to "test-password", "Backup folder" to "/backups")) {
            compose.onNodeWithText(label).performScrollTo().performTextReplacement(value)
        }
        compose.onNodeWithText("Backup password").assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        compose.onNodeWithText("Save backup").performScrollTo().performClick()
        compose.onNodeWithText("Backup settings saved.").assertExists()
        compose.runOnIdle {
            assertEquals(BackupConnection("backup.example.com", "2022", "test-user", "test-password", "/backups"), saved)
        }
        openSettings()
        compose.onNodeWithText("Backup host").performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("backup.example.com")))
        compose.onNodeWithText("Backup password").performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("test-password")))
    }

    @Test
    fun invalidBackupAndCancelledChangesDoNotOverwriteSavedConnection() {
        val original = BackupConnection("backup.example.com", "21", "test-user", "test-password", "/backups")
        var saves = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {},
                loadBackup = { original }, saveBackup = { saves++ })
        }
        openSettings()
        for ((label, invalid, valid, error) in listOf(
            listOf("Backup host", "", original.host, "Enter a valid backup host."),
            listOf("Backup port", "65536", original.port, "Enter a backup port between 1 and 65535."),
            listOf("Backup username", "", original.username, "Enter a backup username."),
            listOf("Backup password", "", original.password, "Enter a backup password."),
            listOf("Backup folder", "relative", original.folder, "Enter an absolute backup folder starting with /."),
        )) {
            compose.onNodeWithText(label).performScrollTo().performTextReplacement(invalid)
            compose.onNodeWithText("Save backup").performScrollTo().performClick()
            compose.onNodeWithText(error).performScrollTo().assertExists()
            compose.runOnIdle { assertEquals(0, saves) }
            compose.onNodeWithText(label).performScrollTo().performTextReplacement(valid)
        }
        compose.onNodeWithText("Backup host").performScrollTo().performTextReplacement("discarded.example.com")
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        openSettings()
        compose.onNodeWithText("Backup host").performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString(original.host)))
        compose.runOnIdle { assertEquals(0, saves) }
    }

    @Test
    fun backupRejectsRunningActionsWithoutStartingATransfer() {
        val state = mutableStateOf(ChatState(phase = ChatPhase.Starting))
        var backups = 0
        compose.setContent {
            App(state.value, {}, { "" }, {}, onBackup = { backups++; "backup.tar.gz" })
        }
        openSettings()
        for (phase in listOf(ChatPhase.Starting, ChatPhase.Responding)) {
            compose.runOnIdle { state.value = ChatState(phase = phase) }
            compose.onNodeWithText("Back up now").performScrollTo().performClick()
            compose.onNodeWithText("Actions are running. Wait until they finish before backing up.")
                .performScrollTo().assertExists()
            compose.runOnIdle { assertEquals(0, backups) }
        }
    }

    @Test
    fun backupRunsWithoutSavingDraftsAndKeepsSettingsOpen() {
        var backups = 0
        var saves = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "saved-key" }, { saves++ },
                loadBackup = { BackupConnection("saved.example.com", "21", "user", "password", "/backups") },
                saveBackup = { saves++ },
                onBackup = { backups++; "backup.tar.gz" })
        }
        openSettings()
        compose.onNodeWithText("API key").performScrollTo().performTextReplacement("unsaved-key")
        compose.onNodeWithText("Backup host").performScrollTo().performTextReplacement("")
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Backup saved as backup.tar.gz.").performScrollTo().assertExists()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Backup host").performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
        compose.onNodeWithText("API key").performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("unsaved-key")))
        compose.runOnIdle {
            assertEquals(1, backups)
            assertEquals(0, saves)
        }
    }

    @Test
    fun failedBackupShowsASafeErrorAndCanBeRetried() {
        var backups = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "" }, {}, onBackup = {
                backups++
                if (backups == 1) error("secret-password")
                "retried-backup.tar.gz"
            })
        }
        openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Could not complete the backup. Check the saved connection and try again.")
            .performScrollTo().assertExists()
        compose.onNodeWithText("secret-password", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("Backup saved as retried-backup.tar.gz.").performScrollTo().assertExists()
        compose.runOnIdle { assertEquals(2, backups) }
    }

    @Test
    fun backupDisablesSettingsAndBackUntilItFinishes() {
        val result = CompletableDeferred<String>()
        var backups = 0
        compose.setContent {
            App(ChatState(phase = ChatPhase.Ready), {}, { "saved-key" }, {},
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) },
                onBackup = { backups++; result.await() })
        }
        openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Backing up…").performScrollTo().assertExists()
        for (label in listOf("API key", "Save", "Cancel",
            "Backup host", "Backup port", "Backup username", "Backup password", "Backup folder", "Save backup")) {
            compose.onNodeWithText(label).performScrollTo().assertIsNotEnabled()
        }
        compose.onNodeWithContentDescription("Back").performScrollTo().assertIsNotEnabled()
        pressBack()
        compose.onNodeWithText("Back up now").assertIsNotEnabled()
        compose.onNodeWithText("Backing up…").assertExists()
        compose.runOnIdle {
            assertEquals(1, backups)
            result.complete("completed-backup.tar.gz")
        }
        compose.onNodeWithText("Backup saved as completed-backup.tar.gz.").performScrollTo().assertExists()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled()
        compose.onNodeWithContentDescription("Back").performScrollTo().assertIsEnabled()
    }
}
