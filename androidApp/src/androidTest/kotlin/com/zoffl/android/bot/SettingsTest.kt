package com.zoffl.android.bot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.pressBack
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test

class SettingsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun incompletePiRepliesDoNotBecomeConfiguredOrEmptyState() {
        Assert.assertThrows(SerializationException::class.java) {
            assertNotNull(Json.decodeFromString<ModelProvider>("""{"id":"openai","name":"OpenAI","configured":true,"methods":[]}"""))
        }
        Assert.assertThrows(SerializationException::class.java) {
            assertNotNull(Json.decodeFromString<ProviderMethod>("""{"id":"api_key","name":"API key","status":"configured"}"""))
        }
        Assert.assertThrows(SerializationException::class.java) {
            assertNotNull(Json.decodeFromString<ProviderCatalog>("{}"))
        }
    }

    @Test
    fun unreadAndFailedSettingsDoNotClaimEmptyConfiguration() {
        val providers = CompletableDeferred<Result<ProviderCatalog, String>>()
        val backup = CompletableDeferred<Result<BackupConnection, String>>()
        var providerLoads = 0
        var failBackupRead = true
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{ if (++providerLoads == 1) providers.await() else Result.Success(ProviderCatalog()) },
                loadBackup = loadBackup@{ if (failBackupRead) backup.await() else Result.Success(BackupConnection("saved.example.com", "22", "user", "password", "/backups")) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("Not configured").assertDoesNotExist()
        compose.onNodeWithText("No model selected").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, providerLoads)
            backup.complete(Result.Failure("Backup settings could not be read."))
        }
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("Not configured").assertDoesNotExist()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithTag("loading-layer").assertIsDisplayed()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        compose.onNodeWithText("Add provider").assertDoesNotExist()
        compose.onNodeWithText("Choose model").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertIsEnabled()
        compose.runOnIdle { providers.complete(Result.Failure("Pi settings could not be read.")) }
        compose.onNodeWithText("Pi settings could not be read.").assertIsDisplayed()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.onNodeWithText("No configured providers").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("No configured providers").assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, providerLoads) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("Could not load the backup settings.").assertIsDisplayed()
        compose.onNodeWithText("Backup host").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.runOnIdle { failBackupRead = false }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("Backup host").assertIsDisplayed()
        compose.onNodeWithText("saved.example.com").assertIsDisplayed()
    }

    @Test
    fun returningFromConnectionKeepsTheHomeScrollPosition() {
        compose.setContent {
            Box(Modifier.height(500.dp)) {
                App(
                    components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                    onSend = {},
                    loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
                )
            }
        }
        compose.openSettings()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("Backup host").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Back up now").assertIsDisplayed()
    }

    @Test
    fun settingsHomeReadsBackupOnceForItsEntry() {
        var loads = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = loadBackup@{
                    loads++
                    Result.Success(BackupConnection())
                },
            )
        }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Settings").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(1_000)
            compose.runOnIdle { assertEquals(1, loads) }
            compose.onNodeWithContentDescription("Back").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithText("Device control").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, loads) }
    }

    @Test
    fun providerScreensReuseTheCatalogueWhenResumed() {
        var loads = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{
                    loads++
                    Result.Success(ProviderCatalog())
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.openSettings()
        compose.onNodeWithText("Device control").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connection").performClick()
        compose.onNodeWithText("Backup host").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { assertEquals(1, loads) }
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("No configured providers").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, loads) }
        compose.openDefaultModel("No default model")
        compose.runOnIdle { assertEquals(1, loads) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Providers and models").performClick()
        compose.onNodeWithText("No configured providers").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, loads) }
    }

    @Test
    fun pendingCatalogDoesNotBlockBackAndCanLoadOnReturn() {
        val result = CompletableDeferred<ProviderCatalog>()
        var loads = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadProviders = loadProviders@{
                    loads++
                    Result.Success(result.await())
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        try {
            compose.openSettings()
            compose.onNodeWithText("Providers and models").performClick()
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").assertIsEnabled()
            pressBack()
            compose.onNodeWithText("Connection").assertIsDisplayed()
            compose.onNodeWithText("Loading settings...").assertDoesNotExist()
            compose.runOnIdle { assertEquals(1, loads) }
            compose.onNodeWithText("Providers and models").performClick()
            compose.runOnIdle {
                assertEquals(1, loads)
                result.complete(ProviderCatalog())
            }
            compose.onNodeWithText("No configured providers").assertIsDisplayed()
        } finally { result.cancel() }
    }
}
