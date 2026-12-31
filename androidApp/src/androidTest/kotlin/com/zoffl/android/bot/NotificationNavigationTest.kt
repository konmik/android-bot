package com.zoffl.android.bot

import com.zoffl.android.bot.stateful.search.SearchPreferences

import com.zoffl.android.bot.util.Result

import org.koin.mp.KoinPlatform

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.IncomingDeviceRequest
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.notifications.UserNotifications
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.openChatFromNotification
import com.zoffl.android.bot.ui.rememberAppBackStack
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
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
import com.zoffl.android.bot.gateway.settings.BackupConnection

class NotificationNavigationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val router = KoinPlatform.getKoin().get<DeviceCommandHandler>()
    private val projectChats = KoinPlatform.getKoin().get<ProjectChats>()
    private val tags = mutableListOf<String>()
    private val first = Project("First bot", "first")
    private val second = Project("Second bot", "second")
    private val bots = listOf(first, second)
    private val preferences = context.getSharedPreferences("linux-projects", Context.MODE_PRIVATE)
    private var previousItems: String? = null
    private var previousSelected: String? = null

    @Before
    fun setUp() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        previousItems = preferences.getString("items", null)
        previousSelected = preferences.getString("selected-folder", null)
        preferences.edit().remove("selected-folder").commit()
        runBlocking {
            for (bot in bots) {
                if (projectChats.hasProject(bot.folder).assertSuccess()) projectChats.delete(bot.folder)
                projectChats.create(bot.name, bot.folder).assertSuccess()
            }
        }
    }

    @After
    fun tearDown() {
        tags.forEach { manager.cancel(it, 0) }
        runBlocking {
            for (bot in bots) {
                if (projectChats.hasProject(bot.folder).assertSuccess()) projectChats.delete(bot.folder)
            }
        }
        preferences.edit().putString("items", previousItems).putString("selected-folder", previousSelected).commit()
    }

    @Test
    @LargeTest
    fun notificationTargetsKeepTheirOwnBotsAndDefaultOpensTheApp() {
        check(preferences.edit().putString("selected-folder", second.folder).commit())
        val firstNotification = post(null, "/projects/${first.folder}")
        saveBots(listOf(first.copy(name = "Renamed bot"), second.copy(name = "Renamed bot")))
        val secondNotification = post(second.folder)
        val renamedNotification = post(null, "/projects/${first.folder}/child")
        val defaultNotification = post(null, "/workspace")
        assertNotEquals(firstNotification.contentIntent, secondNotification.contentIntent)
        assertNotEquals(firstNotification.contentIntent, defaultNotification.contentIntent)
        try {
            fun click(notification: Notification): String? {
                val delivered = AtomicReference<Intent>()
                val finished = CountDownLatch(1)
                notification.contentIntent.send(context, 0, null, { _, intent, _, _, _ ->
                    delivered.set(intent)
                    finished.countDown()
                }, null)
                assertTrue("The notification launch did not finish", finished.await(5, TimeUnit.SECONDS))
                val intent = delivered.get()
                assertEquals(MainActivity::class.java.name, intent.component?.className)
                return KoinPlatform.getKoin().get<UserNotifications>().notificationProjectFolder(intent)
            }
            assertEquals(first.folder, click(firstNotification))
            assertEquals(second.folder, click(secondNotification))
            assertEquals(first.folder, click(renamedNotification))
            assertEquals(first.folder, click(firstNotification))
            assertNull(click(defaultNotification))
        } finally {
            instrumentation.runOnMainSync {
                Stage.values().flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }
                    .filterIsInstance<MainActivity>().distinct().forEach { it.finish() }
            }
            context.stopService(Intent(context, SessionService::class.java))
            instrumentation.waitForIdleSync()
            runBlocking { KoinPlatform.getKoin().get<ProjectSessionRegistry>().activate() }
        }
    }

    @Test
    fun notificationRequestsFollowTheFolderAcrossBackAndRestoration() {
        lateinit var backStack: NavBackStack<NavKey>
        val secondRequest = Destination.Chat(second.folder)
        val recreated = Project("Recreated bot", second.folder)
        var projects by mutableStateOf(ProjectsState(bots))
        var catalog by mutableStateOf(ProviderCatalog())
        val selections = mutableListOf<String?>()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            backStack = rememberAppBackStack()
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), providers = fixtureProvider(catalog), projects = projects, device = fixtureDevice(true), credentialStatus = storedScreenCredential())),
                onSend = {},
                loadProviders = loadProviders@{ Result.Success(catalog) },
                backStack = backStack,
                onSelectProject = onSelectProject@{ id ->
                    selections += id; projects = projects.copy(selectedFolder = id)
                    Result.Success(Unit)
                },
            )
        }
        compose.runOnIdle { assertTrue(selections.isEmpty()); catalog = authenticatedModelCatalog() }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { backStack.openChatFromNotification(Destination.Chat(first.folder)) }
        compose.onNodeWithText(first.name).assertIsDisplayed()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(first.folder), selections) }
        compose.runOnIdle { backStack.openChatFromNotification(secondRequest) }
        compose.onNodeWithText(second.name).assertIsDisplayed()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(first.folder, second.folder), selections) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle {
            projects = ProjectsState(listOf(first, recreated))
            backStack.openChatFromNotification(secondRequest)
        }
        compose.onNodeWithText(recreated.name).assertIsDisplayed()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(first.folder, second.folder, second.folder), selections) }
    }

    @Test
    fun notificationOpensProjectNamedNullFromGeneralChat() {
        val project = Project("Null project", "null")
        val request = Destination.Chat(project.folder)
        lateinit var backStack: NavBackStack<NavKey>
        compose.setContent {
            backStack = rememberAppBackStack()
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(),
                    providers = fixtureProvider(authenticatedModelCatalog()), projects = ProjectsState(listOf(project)),
                    device = fixtureDevice(true), credentialStatus = storedScreenCredential())),
                onSend = {},
                backStack = backStack,
            )
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Chat").assertIsDisplayed()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { backStack.openChatFromNotification(request) }
        compose.onNodeWithText(project.name).assertIsDisplayed()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { backStack.openChatFromNotification(request) }
        compose.onNodeWithText(project.name).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun unknownFoldersNamesAndMalformedBotsDoNotPost() = runBlocking {
        val owner = testDeviceControl().register(DisplayPolicy.VirtualOnly)
        try {
            for ((bot, code) in listOf(
                JsonPrimitive("missing-folder") to "unknown_bot",
                JsonPrimitive(first.name) to "unknown_bot",
                JsonPrimitive(" ") to "invalid_argument",
                JsonPrimitive(3) to "invalid_argument",
            )) {
                val id = UUID.randomUUID().toString()
                val decoded = decodeDeviceRequest(buildJsonObject {
                    put("id", id); put("owner", owner); put("command", "notification")
                    put("args", buildJsonObject { put("title", "Question"); put("body", "Reply?"); put("bot", bot) })
                }.toString())
                val error = when (decoded) {
                    is Result.Failure -> decoded.error.error
                    is Result.Success -> router.execute(decoded.value).assertFailure()
                }
                assertEquals(code, error.code)
                assertTrue(manager.activeNotifications.none { it.tag == "assistant-$id" })
            }
        } finally {
            testDeviceControl().unregister(owner)
        }
    }

    @Test
    fun notificationLeavesSettingsWhileBackupLoadIsPendingAndBackStillWorks() {
        lateinit var backStack: NavBackStack<NavKey>
        var projects by mutableStateOf(ProjectsState(bots))
        val backup = CompletableDeferred<BackupConnection>()
        var loading = false
        compose.setContent {
            backStack = rememberAppBackStack()
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), providers = fixtureProvider(authenticatedModelCatalog()), projects = projects, device = fixtureDevice(true), credentialStatus = storedScreenCredential())),
                onSend = {},
                loadBackup = loadBackup@{
                    loading = true
                    Result.Success(backup.await())
                },
                backStack = backStack,
                onSelectProject = onSelectProject@{
                    projects = projects.copy(selectedFolder = it)
                    Result.Success(Unit)
                },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.waitUntil(5000) { loading }
        compose.runOnIdle { backStack.openChatFromNotification(Destination.Chat(first.folder)) }
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun notificationReceivedWhileStoppedOpensAfterTheActivityStarts() {
        lateinit var backStack: NavBackStack<NavKey>
        var projects by mutableStateOf(ProjectsState(bots))
        val selections = mutableListOf<String?>()
        compose.setContent {
            backStack = rememberAppBackStack()
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), providers = fixtureProvider(authenticatedModelCatalog()), projects = projects, device = fixtureDevice(true), credentialStatus = storedScreenCredential())),
                onSend = {},
                backStack = backStack,
                onSelectProject = { id ->
                    selections += id
                    projects = projects.copy(selectedFolder = id)
                    Result.Success(Unit)
                },
            )
        }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        instrumentation.runOnMainSync {
            backStack.openChatFromNotification(Destination.Chat(first.folder))
        }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync { assertTrue(selections.isEmpty()) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText(first.name).assertIsDisplayed()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(first.folder), selections) }
    }

    private fun post(bot: String?, cwd: String? = null): Notification = runBlocking {
        val id = UUID.randomUUID().toString()
        val tag = "assistant-$id"
        tags += tag
        val owner = testDeviceControl().register(DisplayPolicy.VirtualOnly, cwd)
        try {
            router.execute(IncomingDeviceRequest(id, owner, 10_000,
                IncomingDeviceOperation.Notification("Question", "Reply?", bot))).assertSuccess()
        } finally {
            testDeviceControl().unregister(owner)
        }
        compose.waitUntil(5000) { manager.activeNotifications.any { it.tag == tag } }
        manager.activeNotifications.first { it.tag == tag }.notification
    }

    private fun saveBots(projects: List<Project>) {
        val items = JSONArray(projects.map {
            JSONObject().put("name", it.name).put("folder", it.folder)
        })
        check(preferences.edit().putString("items", items.toString()).commit())
    }
}
