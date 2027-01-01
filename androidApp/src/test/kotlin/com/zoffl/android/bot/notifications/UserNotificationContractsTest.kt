package com.zoffl.android.bot.notifications

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.zoffl.android.bot.DeviceTestOwners
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.IncomingDeviceRequest
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.notifications.NotificationFailure
import com.zoffl.android.bot.gateway.notifications.UserNotifications
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistryState
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [37])
class UserNotificationContractsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val projectExtra = "com.zoffl.android.bot.notification.PROJECT_FOLDER"

    private fun notifications(dispatcher: CoroutineDispatcher, service: NotificationManager = manager) = UserNotifications(
        spyk(app) { every { getSystemService(Context.NOTIFICATION_SERVICE) } returns service },
        mockDispatchers(dispatcher),
    )

    private fun router(device: AndroidDeviceControl, dispatcher: CoroutineDispatcher, service: NotificationManager = manager): DeviceCommandHandler {
        val store = ProjectStore(app, AgentStorage(app, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        val registry = mockk<ProjectSessionRegistry> {
            every { state } returns MutableStateFlow(ProjectSessionRegistryState())
            every { rejectedPrompts } returns emptyFlow()
        }
        val socketGateway = mockk<DeviceSocketGateway> { every { events } returns emptyFlow() }
        return DeviceCommandHandler(
            mockk(),
            notifications(dispatcher, service),
            ProjectChats(store, ProjectLock(mockDispatchers()), registry, mockk(), mockDispatchers(dispatcher)),
            mockk(),
            device,
            mockk(),
            mockAppAnalytics(),
            socketGateway,
            mockDispatchers(dispatcher),
        )
    }

    private fun notice(id: String, owner: String, bot: String? = null) = IncomingDeviceRequest(
        id, owner, 10_000, IncomingDeviceOperation.Notification("Task finished", "First line\nSecond line", bot),
    )

    private fun projectsJson(vararg items: Project) = JsonArray(items.map {
        buildJsonObject { put("name", it.name); put("folder", it.folder) }
    }).toString()

    @Test
    fun disabledAppNotificationsReturnPermissionFailureAndCanBeRetried() = runTest {
        val notifications = notifications(StandardTestDispatcher(testScheduler))
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(NotificationFailure.PermissionRequired, notifications.post("notice", "Task finished", "First line\nSecond line").assertFailure())
        assertTrue(manager.activeNotifications.isEmpty())
        shadowOf(manager).setNotificationsEnabled(true)
        notifications.post("notice", "Task finished", "First line\nSecond line").assertSuccess()
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun aBlockedChannelDoesNotPostEvenWhenAppNotificationsAreEnabled() = runTest {
        manager.createNotificationChannel(NotificationChannel("user-notifications", "Task notifications", NotificationManager.IMPORTANCE_NONE))
        shadowOf(manager).setNotificationsEnabled(true)
        assertEquals(NotificationFailure.PermissionRequired, notifications(StandardTestDispatcher(testScheduler)).post("notice", "Task finished", "First line\nSecond line").assertFailure())
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel("user-notifications").importance)
    }

    @Test
    fun anApplicationWithoutALauncherStillPostsTheMessageWithoutAClickTarget() = runTest {
        var disabled = 0
        while (true) {
            val launcher = app.packageManager.getLaunchIntentForPackage(app.packageName)?.component ?: break
            app.packageManager.setComponentEnabledSetting(launcher, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            disabled++
        }
        assertTrue(disabled > 0)
        assertNull(app.packageManager.getLaunchIntentForPackage(app.packageName))
        notifications(StandardTestDispatcher(testScheduler)).post("notice", "Task finished", "First line\nSecond line").assertSuccess()
        val posted = manager.activeNotifications.single()
        assertEquals("assistant-notice", posted.tag)
        assertEquals(0, posted.id)
        assertEquals(R.drawable.ic_notification, posted.notification.smallIcon.resId)
        assertEquals("Task finished", posted.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("First line\nSecond line", posted.notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertNull(posted.notification.contentIntent)
    }

    @Test
    fun corruptProjectRecordsPreventPostingAndRepairAllowsRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", "not-json").commit())
        val device = DeviceTestOwners(dispatcher).deviceControl
        val router = router(device, dispatcher)
        val owner = device.register(DisplayPolicy.VirtualOnly)
        assertEquals("notification_failed", router.execute(notice("notice", owner, "bot")).assertFailure().code)
        assertTrue(manager.activeNotifications.isEmpty())
        check(preferences.edit().putString("items", projectsJson(Project("Bot", "bot"))).commit())
        assertEquals(DeviceResult.Posted, router.execute(notice("notice", owner, "bot")).assertSuccess())
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun permissionRevokedWhilePostingReturnsFailureAndAllowsRetry() = runTest {
        var failure: RuntimeException? = null
        val service = spyk(manager) {
            every { notify(any<String>(), any(), any()) } answers {
                failure?.let { throw it }
                callOriginal()
            }
        }
        val notifications = notifications(StandardTestDispatcher(testScheduler), service)
        failure = SecurityException("Notification access revoked")
        assertEquals(NotificationFailure.PermissionRequired, notifications.post("notice", "Task finished", "First line\nSecond line").assertFailure())
        assertTrue(manager.activeNotifications.isEmpty())
        failure = null
        notifications.post("notice", "Task finished", "First line\nSecond line").assertSuccess()
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun notificationServiceFailuresReturnTheirMessageAndAllowRetry() = runTest {
        var failure: RuntimeException? = null
        val service = spyk(manager) {
            every { notify(any<String>(), any(), any()) } answers {
                failure?.let { throw it }
                callOriginal()
            }
        }
        val notifications = notifications(StandardTestDispatcher(testScheduler), service)
        for ((error, message) in listOf(
            IllegalStateException("Notification service unavailable") to "Notification service unavailable",
            IllegalStateException() to "Could not post the notification.",
        )) {
            failure = error
            assertEquals(NotificationFailure.Failed(message), notifications.post("notice", "Task finished", "First line\nSecond line").assertFailure())
            assertTrue(manager.activeNotifications.isEmpty())
        }
        failure = null
        notifications.post("notice", "Task finished", "First line\nSecond line").assertSuccess()
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun invalidNotificationArgumentsAreRejectedWithoutPosting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val device = DeviceTestOwners(dispatcher).deviceControl
        val owner = device.register(DisplayPolicy.VirtualOnly)
        for (args in listOf(
            buildJsonObject { put("title", "Title") },
            buildJsonObject { put("title", 3); put("body", "Body") },
            buildJsonObject { put("title", "Title"); put("body", " \n") },
            buildJsonObject { put("title", JsonNull); put("body", "Body") },
            buildJsonObject { put("title", "Title"); put("body", "Body"); put("bot", " ") },
        )) {
            val raw = buildJsonObject { put("id", "bad"); put("owner", owner); put("command", "notification"); put("args", args) }.toString()
            assertEquals("invalid_argument", decodeDeviceRequest(raw).assertFailure().error.code)
        }
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun notificationUsesOriginatingFolderInsteadOfSelectedBot() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = Project("First bot", "first")
        val second = Project("Second bot", "second")
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", projectsJson(first, second)).putString("selected-folder", second.folder).commit())
        val device = DeviceTestOwners(dispatcher).deviceControl
        val notifications = notifications(dispatcher)
        val router = router(device, dispatcher)
        for ((index, cwd) in listOf("/projects/first", "/projects/first/child/folder").withIndex()) {
            val owner = device.register(DisplayPolicy.VirtualOnly, cwd)
            router.execute(notice("origin-$index", owner)).assertSuccess()
            val notification = manager.activeNotifications.single { it.tag == "assistant-origin-$index" }.notification
            assertEquals(first.folder, notifications.notificationProjectFolder(shadowOf(notification.contentIntent).savedIntent))
        }
        val explicitOwner = device.register(DisplayPolicy.VirtualOnly, "/projects/first")
        router.execute(notice("explicit", explicitOwner, "second")).assertSuccess()
        val explicit = manager.activeNotifications.single { it.tag == "assistant-explicit" }.notification
        assertEquals(second.folder, notifications.notificationProjectFolder(shadowOf(explicit.contentIntent).savedIntent))
    }

    @Test
    fun notificationRouterUsesTheValidatedOwnersWorkingDirectory() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val project = Project("Origin", "origin")
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", projectsJson(project)).commit())
        val device = DeviceTestOwners(dispatcher).deviceControl
        val notifications = notifications(dispatcher)
        val router = router(device, dispatcher)
        val owner = device.register(DisplayPolicy.VirtualOnly, "/projects/origin/child")
        router.execute(notice("routed", owner)).assertSuccess()
        val notification = manager.activeNotifications.single().notification
        assertEquals(project.folder, notifications.notificationProjectFolder(shadowOf(notification.contentIntent).savedIntent))
        device.unregister(owner)
        assertEquals("invalid_owner", router.execute(notice("inactive", owner)).assertFailure().code)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun unknownOrUnrelatedWorkingDirectoriesOpenTheApp() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", projectsJson(Project("Bot", "bot"))).putString("selected-folder", "bot").commit())
        val device = DeviceTestOwners(dispatcher).deviceControl
        val notifications = notifications(dispatcher)
        val router = router(device, dispatcher)
        for ((index, cwd) in listOf(null, "/workspace", "/other/projects/bot", "/projects/missing", "/projects/bot-other").withIndex()) {
            val owner = device.register(DisplayPolicy.VirtualOnly, cwd)
            router.execute(notice("app-$index", owner)).assertSuccess()
            val notification = manager.activeNotifications.single { it.tag == "assistant-app-$index" }.notification
            assertNull(notifications.notificationProjectFolder(shadowOf(notification.contentIntent).savedIntent))
        }
    }

    @Test
    fun explicitBotAcceptsOnlyPersistedFolders() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val project = Project("Bot name", "bot-folder")
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", projectsJson(project)).commit())
        val device = DeviceTestOwners(dispatcher).deviceControl
        val router = router(device, dispatcher)
        val owner = device.register(DisplayPolicy.VirtualOnly)
        for (bot in listOf(project.name, "missing", "/projects/bot-folder")) {
            assertEquals("unknown_bot", router.execute(notice("bad-bot", owner, bot)).assertFailure().code)
        }
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun originatingBotStillRequiresNotificationPermission() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", projectsJson(Project("Bot", "bot"))).commit())
        shadowOf(manager).setNotificationsEnabled(false)
        val device = DeviceTestOwners(dispatcher).deviceControl
        val router = router(device, dispatcher)
        val owner = device.register(DisplayPolicy.VirtualOnly, "/projects/bot")
        assertEquals("permission_required", router.execute(notice("origin", owner)).assertFailure().code)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun incompleteOrUnrelatedExternalIntentsDoNotOpenABot() = runTest {
        val notifications = notifications(StandardTestDispatcher(testScheduler))
        fun request(uri: String? = "com.zoffl.android.bot://notification/notice") = Intent().putExtra(projectExtra, "bot").apply {
            data = uri?.let(Uri::parse)
        }
        val invalid = listOf(
            Intent().setData(Uri.parse("com.zoffl.android.bot://notification/notice")),
            request().putExtra(projectExtra, " "),
            request(null),
            request("https://notification/notice"),
            request("com.zoffl.android.bot://other/notice"),
            request("com.zoffl.android.bot://notification"),
            request("com.zoffl.android.bot:/notice"),
        )
        invalid.forEach { assertNull(notifications.notificationProjectFolder(it)) }
        assertEquals("bot", notifications.notificationProjectFolder(request()))
    }
}
