package com.zoffl.mybot.notifications

import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.service.device.DeviceCommandRouter
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import io.mockk.mockk

import android.content.Context
import io.mockk.every
import io.mockk.spyk
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.util.appJson
import kotlinx.serialization.json.JsonPrimitive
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
import com.zoffl.mybot.gateway.notifications.UserNotifications

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [37])
class UserNotificationContractsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val projectExtra = "com.zoffl.mybot.notification.PROJECT_ID"
    private fun notifications(service: NotificationManager = manager) = UserNotifications(
        spyk(app) { every { getSystemService(Context.NOTIFICATION_SERVICE) } returns service },
        ProjectStore(app, AgentStorage(app)),
    )
    private fun arguments(bot: String? = null) = buildJsonObject {
        put("title", "Task finished"); put("body", "First line\nSecond line")
        if (bot != null) put("bot", bot)
    }

    @Test
    fun disabledAppNotificationsReturnPermissionFailureAndCanBeRetried() {
        val notifications = notifications()
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals("permission_required", notifications.post("notice", arguments()).assertFailure().code)
        assertTrue(manager.activeNotifications.isEmpty())
        shadowOf(manager).setNotificationsEnabled(true)
        assertEquals(JsonPrimitive(true), notifications.post("notice", arguments()).assertSuccess()["posted"])
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun aBlockedChannelDoesNotPostEvenWhenAppNotificationsAreEnabled() {
        manager.createNotificationChannel(NotificationChannel("user-notifications", "Task notifications", NotificationManager.IMPORTANCE_NONE))
        shadowOf(manager).setNotificationsEnabled(true)
        assertEquals("permission_required", notifications().post("notice", arguments()).assertFailure().code)
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel("user-notifications").importance)
    }

    @Test
    fun anApplicationWithoutALauncherStillPostsTheMessageWithoutAClickTarget() {
        val launcher = checkNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName)?.component)
        app.packageManager.setComponentEnabledSetting(launcher, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        assertNull(app.packageManager.getLaunchIntentForPackage(app.packageName))
        notifications().post("notice", arguments()).assertSuccess()
        val posted = manager.activeNotifications.single()
        assertEquals("assistant-notice", posted.tag)
        assertEquals(0, posted.id)
        assertEquals("Task finished", posted.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("First line\nSecond line", posted.notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertNull(posted.notification.contentIntent)
    }

    @Test
    fun corruptProjectRecordsPreventPostingAndRepairAllowsRetry() {
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", "not-json").commit())
        val notifications = notifications()
        assertEquals("notification_failed", notifications.post("notice", arguments("bot")).assertFailure().code)
        assertTrue(manager.activeNotifications.isEmpty())
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(Project("bot", "Bot", "bot")))).commit())
        notifications.post("notice", arguments("bot")).assertSuccess()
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
        assertEquals("permission_required", notifications.post("notice", arguments()).assertFailure().code)
        assertTrue(manager.activeNotifications.isEmpty())
        failure = null
        notifications.post("notice", arguments()).assertSuccess()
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
            val failure = notifications.post("notice", arguments()).assertFailure()
            assertEquals("notification_failed", failure.code)
            assertEquals(message, failure.message)
            assertTrue(manager.activeNotifications.isEmpty())
        }
        failure = null
        notifications.post("notice", arguments()).assertSuccess()
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun notificationUsesOriginatingFolderInsteadOfSelectedBot() {
        val first = Project("8c2d217a-a195-4ad2-91b3-366e346baf25", "First bot", "first")
        val second = Project("b29396c2-ea68-4270-954b-f62930f39721", "Second bot", "second")
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(first, second))).putString("selected", second.id).commit())
        val notifications = notifications()
        for ((index, cwd) in listOf("/projects/first", "/projects/first/child/folder").withIndex()) {
            notifications.post("origin-$index", arguments(), cwd).assertSuccess()
            val notification = manager.activeNotifications.single { it.tag == "assistant-origin-$index" }.notification
            assertEquals(first.id, UserNotifications.notificationProjectId(shadowOf(notification.contentIntent).savedIntent))
        }
        notifications.post("explicit", arguments("second"), "/projects/first").assertSuccess()
        val explicit = manager.activeNotifications.single { it.tag == "assistant-explicit" }.notification
        assertEquals(second.id, UserNotifications.notificationProjectId(shadowOf(explicit.contentIntent).savedIntent))
    }

    @Test
    fun notificationRouterUsesTheValidatedOwnersWorkingDirectory() = runTest {
        val project = Project("origin-id", "Origin", "origin")
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(project))).commit())
        val device = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val router = DeviceCommandRouter(mockk(), notifications(), mockk(), mockk(), device, mockk())
        val owner = device.register(DisplayPolicy.VirtualOnly, "/projects/origin/child")
        router.execute(DeviceRequest("routed", owner, "notification", arguments())).assertSuccess()
        val notification = manager.activeNotifications.single().notification
        assertEquals(project.id, UserNotifications.notificationProjectId(shadowOf(notification.contentIntent).savedIntent))
        device.unregister(owner).join()
        assertEquals("invalid_owner", router.execute(DeviceRequest("inactive", owner, "notification", arguments())).assertFailure().code)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun unknownOrUnrelatedWorkingDirectoriesOpenTheApp() {
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(Project("bot-id", "Bot", "bot")))).putString("selected", "bot-id").commit())
        val notifications = notifications()
        for ((index, cwd) in listOf(null, "/workspace", "/other/projects/bot", "/projects/missing", "/projects/bot-other").withIndex()) {
            notifications.post("app-$index", arguments(), cwd).assertSuccess()
            val notification = manager.activeNotifications.single { it.tag == "assistant-app-$index" }.notification
            assertNull(UserNotifications.notificationProjectId(shadowOf(notification.contentIntent).savedIntent))
        }
    }

    @Test
    fun explicitBotAcceptsOnlyPersistedFolders() {
        val project = Project("8c2d217a-a195-4ad2-91b3-366e346baf25", "Bot name", "bot-folder")
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(project))).commit())
        for (bot in listOf(project.id, project.name, "missing", "/projects/bot-folder")) {
            assertEquals("unknown_bot", notifications().post("bad-bot", arguments(bot)).assertFailure().code)
        }
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun originatingBotStillRequiresNotificationPermission() {
        val preferences = app.getSharedPreferences("linux-projects", 0)
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(Project("bot-id", "Bot", "bot")))).commit())
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals("permission_required", notifications().post("origin", arguments(), "/projects/bot").assertFailure().code)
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
        invalid.forEach { assertNull(UserNotifications.notificationProjectId(it)) }
        assertEquals("bot", UserNotifications.notificationProjectId(request()))
    }
}
