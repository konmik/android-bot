package com.zoffl.mybot.notifications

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
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.ui.ChatNavigationRequest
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNotificationManager
import com.zoffl.mybot.gateway.notifications.UserNotifications

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [37])
class UserNotificationContractsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val projectExtra = "com.zoffl.mybot.notification.PROJECT_ID"
    private fun notifications() = UserNotifications(app, ProjectStore(app, "notification-projects", AgentStorage(app.filesDir)))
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
        val preferences = app.getSharedPreferences("notification-projects", 0)
        check(preferences.edit().putString("items", "not-json").commit())
        val notifications = notifications()
        assertEquals("notification_failed", notifications.post("notice", arguments("bot")).assertFailure().code)
        assertTrue(manager.activeNotifications.isEmpty())
        check(preferences.edit().putString("items", appJson.encodeToString(listOf(Project("bot", "Bot", "bot")))).commit())
        notifications.post("notice", arguments("bot")).assertSuccess()
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    @Config(shadows = [RejectingNotifications::class])
    fun permissionRevokedWhilePostingReturnsFailureAndAllowsRetry() {
        val service = Shadow.extract<RejectingNotifications>(manager)
        val notifications = notifications()
        service.failure = SecurityException("Notification access revoked")
        assertEquals("permission_required", notifications.post("notice", arguments()).assertFailure().code)
        assertTrue(manager.activeNotifications.isEmpty())
        service.failure = null
        notifications.post("notice", arguments()).assertSuccess()
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    @Config(shadows = [RejectingNotifications::class])
    fun notificationServiceFailuresReturnTheirMessageAndAllowRetry() {
        val service = Shadow.extract<RejectingNotifications>(manager)
        val notifications = notifications()
        for ((error, message) in listOf(
            IllegalStateException("Notification service unavailable") to "Notification service unavailable",
            IllegalStateException() to "Could not post the notification.",
        )) {
            service.failure = error
            val failure = notifications.post("notice", arguments()).assertFailure()
            assertEquals("notification_failed", failure.code)
            assertEquals(message, failure.message)
            assertTrue(manager.activeNotifications.isEmpty())
        }
        service.failure = null
        notifications.post("notice", arguments()).assertSuccess()
        assertEquals(1, manager.activeNotifications.size)
    }

    @Implements(NotificationManager::class)
    class RejectingNotifications : ShadowNotificationManager() {
        var failure: RuntimeException? = null

        @Implementation
        override fun notify(tag: String?, id: Int, notification: Notification) {
            failure?.let { throw it }
            super.notify(tag, id, notification)
        }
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
        invalid.forEach { assertNull(UserNotifications.chatRequest(it)) }
        assertEquals(ChatNavigationRequest("notice", "bot"), UserNotifications.chatRequest(request()))
    }
}
