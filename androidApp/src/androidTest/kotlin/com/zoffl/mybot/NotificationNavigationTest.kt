package com.zoffl.mybot

import com.zoffl.mybot.search.SearchPreferences

import com.zoffl.mybot.result.Result

import org.koin.mp.KoinPlatform

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.notifications.UserNotifications
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.TestApp as App
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.ChatNavigationRequest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import androidx.test.filters.LargeTest
import android.app.Notification
import com.zoffl.mybot.settings.BackupConnection

class NotificationNavigationTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val notifications = KoinPlatform.getKoin().get<UserNotifications>()
    private val tags = mutableListOf<String>()
    private val first = Project("one", "First bot", "first", "first-session")
    private val second = Project("two", "Second bot", "second", "second-session")
    private val bots = listOf(first, second)
    private val preferences = context.getSharedPreferences("linux-projects", Context.MODE_PRIVATE)
    private var previousItems: String? = null
    private var previousSelected: String? = null

    @Before
    fun setUp() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        previousItems = preferences.getString("items", null)
        previousSelected = preferences.getString("selected", null)
        preferences.edit().remove("selected").commit()
        saveBots(bots)
    }

    @After
    fun tearDown() {
        tags.forEach { manager.cancel(it, 0) }
        preferences.edit().putString("items", previousItems).putString("selected", previousSelected).commit()
    }

    @Test
    @LargeTest
    fun notificationTargetsKeepTheirOwnBotsAndDefaultOpensTheApp() {
        val firstNotification = post(first.id)
        saveBots(listOf(first.copy(name = "Renamed bot"), second.copy(name = "Renamed bot")))
        val secondNotification = post(second.id)
        val renamedNotification = post(first.id)
        val defaultNotification = post(null)
        assertNotEquals(firstNotification.contentIntent, secondNotification.contentIntent)
        assertNotEquals(firstNotification.contentIntent, defaultNotification.contentIntent)
        try {
            fun click(notification: Notification): ChatNavigationRequest? {
                val delivered = AtomicReference<Intent>()
                val finished = CountDownLatch(1)
                notification.contentIntent.send(context, 0, null, { _, intent, _, _, _ ->
                    delivered.set(intent)
                    finished.countDown()
                }, null)
                assertTrue("The notification launch did not finish", finished.await(5, TimeUnit.SECONDS))
                val intent = delivered.get()
                assertEquals(MainActivity::class.java.name, intent.component?.className)
                return UserNotifications.chatRequest(intent)
            }
            assertEquals(first.id, click(firstNotification)?.projectId)
            assertEquals(second.id, click(secondNotification)?.projectId)
            assertEquals(first.id, click(renamedNotification)?.projectId)
            assertEquals(first.id, click(firstNotification)?.projectId)
            assertNull(click(defaultNotification))
        } finally {
            instrumentation.runOnMainSync {
                Stage.values().flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }
                    .filterIsInstance<MainActivity>().distinct().forEach { it.finish() }
            }
            context.stopService(Intent(context, SessionService::class.java))
        }
    }

    @Test
    fun coldAndWarmRequestsOpenChatAndAreConsumedAcrossBackAndRestoration() {
        var request by mutableStateOf<ChatNavigationRequest?>(ChatNavigationRequest("first-notification", first.id))
        var projects by mutableStateOf(ProjectsState(bots))
        var catalog by mutableStateOf(ProviderCatalog())
        val selections = mutableListOf<String?>()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            App(
                appStateService = rememberAppState(AppState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), providerCatalog = catalog, projects = projects, deviceControlConnected = true, credentialStatus = storedScreenCredential())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                chatRequest = request,
                onChatRequestHandled = { id -> if (request?.id == id) request = null },
                onSelectProject = onSelectProject@{ id ->
                    selections += id; projects = projects.copy(selectedId = id)
                    Result.Success(Unit)
                },
            )
        }
        compose.runOnIdle { assertTrue(selections.isEmpty()); catalog = authenticatedModelCatalog() }
        compose.onNodeWithText(first.name).assertIsDisplayed()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { assertNull(request); assertEquals(listOf(first.id), selections) }
        compose.runOnIdle { request = ChatNavigationRequest("second-notification", second.id) }
        compose.onNodeWithText(second.name).assertIsDisplayed()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { assertNull(request); assertEquals(listOf(first.id, second.id), selections) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(first.id, second.id), selections) }
    }

    @Test
    fun unknownIdsNamesAndMalformedBotIdsDoNotPost() {
        for ((bot, code) in listOf(
            JsonPrimitive("missing-id") to "unknown_bot",
            JsonPrimitive(first.name) to "unknown_bot",
            JsonPrimitive(" ") to "invalid_argument",
            JsonPrimitive(3) to "invalid_argument",
        )) {
            val id = UUID.randomUUID().toString()
            val error = notifications.post(id, buildJsonObject { put("title", "Question"); put("body", "Reply?"); put("bot", bot) }).assertFailure()
            assertEquals(code, error.code)
            assertTrue(manager.activeNotifications.none { it.tag == "assistant-$id" })
        }
    }

    @Test
    fun notificationLeavesSettingsWhileBackupLoadIsPendingAndBackStillWorks() {
        var request by mutableStateOf<ChatNavigationRequest?>(null)
        var projects by mutableStateOf(ProjectsState(bots))
        val backup = CompletableDeferred<BackupConnection>()
        var loading = false
        compose.setContent {
            App(
                appStateService = rememberAppState(AppState(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture"), chat = ChatState(phase = ChatPhase.Ready), providerCatalog = authenticatedModelCatalog(), projects = projects, deviceControlConnected = true, credentialStatus = storedScreenCredential())),
                onSend = {},
                loadBackup = loadBackup@{
                    loading = true
                    Result.Success(backup.await())
                },
                chatRequest = request,
                onChatRequestHandled = { id -> if (request?.id == id) request = null },
                onSelectProject = onSelectProject@{
                    projects = projects.copy(selectedId = it)
                    Result.Success(Unit)
                },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.waitUntil(5000) { loading }
        compose.runOnIdle { request = ChatNavigationRequest("from-settings", first.id) }
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    private fun post(bot: String?): Notification {
        val id = UUID.randomUUID().toString()
        val tag = "assistant-$id"
        tags += tag
        notifications.post(id, buildJsonObject {
            put("title", "Question")
            put("body", "Reply?")
            bot?.let { put("bot", it) }
        }).assertSuccess()
        compose.waitUntil(5000) { manager.activeNotifications.any { it.tag == tag } }
        return manager.activeNotifications.first { it.tag == tag }.notification
    }

    private fun saveBots(projects: List<Project>) {
        val items = JSONArray(projects.map {
            JSONObject().put("id", it.id).put("name", it.name).put("folder", it.folder).put("sessionId", it.sessionId)
        })
        check(preferences.edit().putString("items", items.toString()).commit())
    }
}
