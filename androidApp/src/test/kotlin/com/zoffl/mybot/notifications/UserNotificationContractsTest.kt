package com.zoffl.mybot.notifications

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.notifications.NotificationFailure
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.util.appJson
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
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
    private val projectExtra = "com.zoffl.mybot.notification.PROJECT_FOLDER"

    private fun notifications(service: NotificationManager = manager) = UserNotifications(
        spyk(app) { every { getSystemService(Context.NOTIFICATION_SERVICE) } returns service },
    )

    private fun router(device: AndroidDeviceControl, service: NotificationManager = manager) = DeviceCommandRouter(
        mockk(),
        notifications(service),
        ProjectStore(app, AgentStorage(app)),
        mockk(),
        mockk(),
        mockk(),
        mockk(),
        device,
        mockk(),
    )

    private fun arguments(bot: String? = null) = buildJsonObject {
        put("title", "Task finished"); put("body", "First line\nSecond line")
        if (bot != null) put("bot", bot)
    }

    @Test
    fun disabledAppNotificationsReturnPermissionFailureAndCanBeRetried() {
        val notifications = notifications()
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(NotificationFailure.PermissionRequired, notifications.post("notice", "Task finished", "First line\nSecond line").assertFailure())
        assertTrue(manager.activeNotifications.isEmpty())
        shadowOf(manager).setNotificationsEnabled(true)
        notifications.post("notice", "Task finished", "First line\nSecond line").assertSuccess()
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun aBlockedChannelDoesNotPostEvenWhenAppNotificationsAreEnabled() {
        manager.createNotificationChannel(NotificationChannel("user-notifications", "Task notifications", NotificationManager.IMPORTANCE_NONE))
        shadowOf(manager).setNotificationsEnabled(true)
        assertEquals(NotificationFailure.PermissionRequired, notifications().post("notice", "Task finished", "First line\nSecond line").assertFailure())
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel("user-notifications").importance)
    }

    @Test
    fun anApplicationWithoutALauncherStillPostsTheMessageWithoutAClickTarget() {
        val launcher = checkNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName)?.component)
        app.packageManager.setComponentEnabledSetting(launcher, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        assertNull(app.packageManager.getLaunchIntentForPackage(app.packageName))
        notifications().post("notice", "Task finished", "First line\nSecond line").assertSuccess()
        val posted = manager.activeNotifications.single()
        assertEquals("assistant-notice", posted.tag)
        assertEquals(0, posted.id)
        assertEquals("Task finished", posted.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("First line\nSecond line", posted.notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertNull(posted.notification.contentIntent)
    }

    @Test
    fun corruptProjectRecordsPreventPostingAndRepairAllowsRetry() = runTest {
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", "not-json").commit())
        val device = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val router = router(device)
        val owner = device.register(DisplayPolicy.VirtualOnly)
        assertEquals("notification_failed", router.execute(DeviceRequest("notice", owner, "notification", arguments("bot"))).assertFailure().code)
        assertTrue(manager.activeNotifications.isEmpty())
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(Project("Bot", "bot")))).commit())
        val result = router.execute(DeviceRequest("notice", owner, "notification", arguments("bot"))).assertSuccess().jsonObject
        assertEquals(JsonPrimitive(true), result["posted"])
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun permissionRevokedWhilePostingReturnsFailureAndAllowsRetry() {
        var failure: RuntimeException? = null
        val service = spyk(manager) {
            every { notify(any<String>(), any(), any()) } answers {
                failure?.let { throw it }
                callOriginal()
            }
        }
        val notifications = notifications(service)
        failure = SecurityException("Notification access revoked")
        assertEquals(NotificationFailure.PermissionRequired, notifications.post("notice", "Task finished", "First line\nSecond line").assertFailure())
        assertTrue(manager.activeNotifications.isEmpty())
        failure = null
        notifications.post("notice", "Task finished", "First line\nSecond line").assertSuccess()
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun notificationServiceFailuresReturnTheirMessageAndAllowRetry() {
        var failure: RuntimeException? = null
        val service = spyk(manager) {
            every { notify(any<String>(), any(), any()) } answers {
                failure?.let { throw it }
                callOriginal()
            }
        }
        val notifications = notifications(service)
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
        val device = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val router = router(device)
        val owner = device.register(DisplayPolicy.VirtualOnly)
        for (args in listOf(
            buildJsonObject { put("title", "Title") },
            buildJsonObject { put("title", 3); put("body", "Body") },
            buildJsonObject { put("title", "Title"); put("body", " \n") },
            buildJsonObject { put("title", JsonNull); put("body", "Body") },
            buildJsonObject { put("title", "Title"); put("body", "Body"); put("bot", " ") },
        )) {
            assertEquals("invalid_argument", router.execute(DeviceRequest("bad", owner, "notification", args)).assertFailure().code)
        }
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun notificationUsesOriginatingFolderInsteadOfSelectedBot() = runTest {
        val first = Project("First bot", "first")
        val second = Project("Second bot", "second")
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(first, second))).putString("selected-folder", second.folder).commit())
        val device = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val router = router(device)
        for ((index, cwd) in listOf("/projects/first", "/projects/first/child/folder").withIndex()) {
            val owner = device.register(DisplayPolicy.VirtualOnly, cwd)
            router.execute(DeviceRequest("origin-$index", owner, "notification", arguments())).assertSuccess()
            val notification = manager.activeNotifications.single { it.tag == "assistant-origin-$index" }.notification
            assertEquals(first.folder, UserNotifications.notificationProjectFolder(shadowOf(notification.contentIntent).savedIntent))
        }
        val explicitOwner = device.register(DisplayPolicy.VirtualOnly, "/projects/first")
        router.execute(DeviceRequest("explicit", explicitOwner, "notification", arguments("second"))).assertSuccess()
        val explicit = manager.activeNotifications.single { it.tag == "assistant-explicit" }.notification
        assertEquals(second.folder, UserNotifications.notificationProjectFolder(shadowOf(explicit.contentIntent).savedIntent))
    }

    @Test
    fun notificationRouterUsesTheValidatedOwnersWorkingDirectory() = runTest {
        val project = Project("Origin", "origin")
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(project))).commit())
        val device = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val router = router(device)
        val owner = device.register(DisplayPolicy.VirtualOnly, "/projects/origin/child")
        router.execute(DeviceRequest("routed", owner, "notification", arguments())).assertSuccess()
        val notification = manager.activeNotifications.single().notification
        assertEquals(project.folder, UserNotifications.notificationProjectFolder(shadowOf(notification.contentIntent).savedIntent))
        device.unregister(owner).join()
        assertEquals("invalid_owner", router.execute(DeviceRequest("inactive", owner, "notification", arguments())).assertFailure().code)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun unknownOrUnrelatedWorkingDirectoriesOpenTheApp() = runTest {
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(Project("Bot", "bot")))).putString("selected-folder", "bot").commit())
        val device = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val router = router(device)
        for ((index, cwd) in listOf(null, "/workspace", "/other/projects/bot", "/projects/missing", "/projects/bot-other").withIndex()) {
            val owner = device.register(DisplayPolicy.VirtualOnly, cwd)
            router.execute(DeviceRequest("app-$index", owner, "notification", arguments())).assertSuccess()
            val notification = manager.activeNotifications.single { it.tag == "assistant-app-$index" }.notification
            assertNull(UserNotifications.notificationProjectFolder(shadowOf(notification.contentIntent).savedIntent))
        }
    }

    @Test
    fun explicitBotAcceptsOnlyPersistedFolders() = runTest {
        val project = Project("Bot name", "bot-folder")
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(project))).commit())
        val device = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val router = router(device)
        val owner = device.register(DisplayPolicy.VirtualOnly)
        for (bot in listOf(project.name, "missing", "/projects/bot-folder")) {
            assertEquals("unknown_bot", router.execute(DeviceRequest("bad-bot", owner, "notification", arguments(bot))).assertFailure().code)
        }
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun originatingBotStillRequiresNotificationPermission() = runTest {
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(Project("Bot", "bot")))).commit())
        shadowOf(manager).setNotificationsEnabled(false)
        val device = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val router = router(device)
        val owner = device.register(DisplayPolicy.VirtualOnly, "/projects/bot")
        assertEquals("permission_required", router.execute(DeviceRequest("origin", owner, "notification", arguments())).assertFailure().code)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun incompleteOrUnrelatedExternalIntentsDoNotOpenABot() {
        fun request(uri: String? = "mybot://notification/notice") = Intent().putExtra(projectExtra, "bot").apply {
            data = uri?.let(Uri::parse)
        }
        val invalid = listOf(
            Intent().setData(Uri.parse("mybot://notification/notice")),
            request().putExtra(projectExtra, " "),
            request(null),
            request("https://notification/notice"),
            request("mybot://other/notice"),
            request("mybot://notification"),
            request("mybot:/notice"),
        )
        invalid.forEach { assertNull(UserNotifications.notificationProjectFolder(it)) }
        assertEquals("bot", UserNotifications.notificationProjectFolder(request()))
    }
}
