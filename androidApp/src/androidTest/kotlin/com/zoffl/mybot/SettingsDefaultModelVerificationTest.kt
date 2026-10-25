package com.zoffl.mybot

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.monitor.RamReading
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderModelsClient
import com.zoffl.mybot.ui.App
import java.io.File
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsDefaultModelVerificationTest {
    private data class Selection(val defaultIndex: Int?, val currentIndex: Int)

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun settingsSummaryMatchesPiDefault() = verifyScreen(defaultModelPage = false)

    @Test
    fun defaultModelSectionMatchesPiDefault() = verifyScreen(defaultModelPage = true)

    @Test
    fun chatStartupSavesPiDefaultBeforeSettingsOpen() = verifyScreen(defaultModelPage = true, chatFirst = true)

    private fun verifyScreen(defaultModelPage: Boolean, chatFirst: Boolean = false) = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        DeviceControl.start(application)
        val directory = File(application.cacheDir, "verify-settings-default-${UUID.randomUUID()}")
        val isolated = object : Application() {
            init { attachBaseContext(application) }
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
        }
        val client = ProviderModelsClient(isolated)
        val sessions = mutableListOf<Pair<ConversationSession, String>>()
        suspend fun open(): ConversationSession {
            val id = UUID.randomUUID().toString()
            val session = ConversationSession(isolated, sessionId = id)
            sessions += session to id
            val ready = withTimeout(120_000) { session.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(ready.error, ChatPhase.Ready, ready.phase)
            return session
        }
        suspend fun close(session: ConversationSession) {
            session.close()
            val id = sessions.first { it.first === session }.second
            kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                PiRuntimeTestBridge.awaitClosed(session, id, continuation)
            }
        }
        var chat by mutableStateOf(ChatState(phase = ChatPhase.Ready))
        var catalog by mutableStateOf<ProviderCatalog?>(null)
        val mismatches = mutableListOf<String>()
        try {
            if (chatFirst) {
                val first = open()
                val model = checkNotNull(first.state.value.model)
                val saved = org.json.JSONObject(File(isolated.filesDir, "pi/agent/settings.json").readText())
                assertEquals(model.provider, saved.getString("defaultProvider"))
                assertEquals(model.modelId, saved.getString("defaultModel"))
                close(first)
            }
            val initial = withTimeout(120_000) { client.load() }
            val models = listOf("deepseek-v4-pro", "deepseek-flash").map { id ->
                initial.models.first { it.provider == "deepseek" && it.modelId == id }.ref
            }
            compose.setContent {
                App(chat, {}, loadProviders = { client.load() }, providerCatalog = catalog,
                    loadBackup = { BackupConnection() })
            }
            val selections = if (chatFirst) listOf(Selection(null, 0)) else
                listOf(Selection(null, 0), Selection(null, 1), Selection(0, 0), Selection(0, 1), Selection(1, 0), Selection(1, 1))
            for (selection in selections) {
                val chosenDefault = selection.defaultIndex?.let { models[it] }
                chosenDefault?.let { client.setDefault(it) }
                client.releaseScreen()
                withTimeout(120_000) { client.load() }
                val current = open()
                current.selectModel(models[selection.currentIndex])
                val fresh = open()
                val piDefault = checkNotNull(fresh.state.value.model)
                val reloaded = client.load()
                chosenDefault?.let { assertEquals("A fresh Pi conversation must use the saved default", it, piDefault) }
                assertEquals("Settings catalog must match a fresh Pi conversation", piDefault, reloaded.defaultModel)
                val persisted = org.json.JSONObject(File(isolated.filesDir, "pi/agent/settings.json").readText())
                assertEquals(piDefault.provider, persisted.getString("defaultProvider"))
                assertEquals(piDefault.modelId, persisted.getString("defaultModel"))
                compose.runOnIdle {
                    chat = current.state.value
                    catalog = reloaded
                }
                compose.onNodeWithContentDescription("Menu").performClick()
                compose.onNodeWithText("Settings").performClick()
                compose.waitUntil(30_000) {
                    compose.onAllNodes(hasText("Providers and models") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                val modelName = reloaded.displayModels.first { it.ref == piDefault }.name
                val providerName = reloaded.providers.first { it.id == piDefault.provider }.name
                if (defaultModelPage) compose.onNodeWithText("Providers and models").performClick()
                try {
                    if (defaultModelPage) {
                        compose.onNodeWithText("Current model").assertDoesNotExist()
                        val heading = compose.onNode(hasText("Default model") and isHeading() and hasAnyAncestor(hasScrollAction()))
                        heading.performScrollTo().assertIsDisplayed()
                        val top = heading.fetchSemanticsNode().boundsInRoot.bottom
                        val bottom = compose.onNodeWithText("Providers").fetchSemanticsNode().boundsInRoot.top
                        val matches = compose.onAllNodesWithText(modelName).fetchSemanticsNodes().count {
                            it.boundsInRoot.center.y > top && it.boundsInRoot.center.y < bottom
                        }
                        assertEquals("Default model section must show $modelName", 1, matches)
                    } else {
                        compose.onNodeWithText("$modelName / $providerName").performScrollTo().assertIsDisplayed()
                    }
                } catch (error: AssertionError) {
                    mismatches += "Pi default ${piDefault.provider}/${piDefault.modelId}, conversation ${chat.model}: ${error.message}"
                }
                if (defaultModelPage) compose.onNodeWithContentDescription("Back").performClick()
                compose.onNodeWithContentDescription("Back").performClick()
                close(current)
                close(fresh)
            }
            assertEquals(mismatches.joinToString("\n"), emptyList<String>(), mismatches)
        } finally {
            sessions.forEach { it.first.close() }
            client.close()
            withContext(NonCancellable) {
                for ((session, id) in sessions) {
                    kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                        PiRuntimeTestBridge.awaitClosed(session, id, continuation)
                    }
                }
                withTimeout(30_000) {
                    val monitor = ProcessMonitor()
                    while (true) {
                        val state = monitor.load()
                        if (state.pi == RamReading.Stopped && state.other == RamReading.Stopped) break
                        delay(50)
                    }
                }
                check(directory.deleteRecursively())
            }
        }
    }
}
