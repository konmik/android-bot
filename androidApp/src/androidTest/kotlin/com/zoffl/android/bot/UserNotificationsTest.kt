package com.zoffl.android.bot

import com.zoffl.android.bot.result.assertSuccess

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.stateful.projects.ProjectChats
import androidx.test.filters.LargeTest
import org.koin.mp.KoinPlatform

class UserNotificationsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val tags = mutableListOf<String>()
    private lateinit var owner: String
    private var socketRetention: DeviceSocketRetentionId? = null

    @Before
    fun setUp() {
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        socketRetention = runBlocking { testDeviceSocketGateway().retain() }.assertSuccess()
        owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
    }

    @After
    fun tearDown() {
        tags.forEach { manager.cancel(it, 0) }
        if (::owner.isInitialized) runBlocking { testDeviceControl().unregister(owner) }
        socketRetention?.let { runBlocking { testDeviceSocketGateway().release(it) } }
    }

    @Test
    @LargeTest
    fun postsDistinctNotificationsWithTitleAndBodyWithoutPhoneControl() {
        val title = "A finished task"
        val body = "First line\nSecond line"
        val first = request(JSONObject().put("title", title).put("body", body))
        assertTrue(first.toString(), first.getBoolean("ok"))
        assertTrue(first.getJSONObject("result").getBoolean("posted"))
        val second = request(JSONObject().put("title", "Another task").put("body", "Another body"))
        assertTrue(second.toString(), second.getBoolean("ok"))
        val until = System.currentTimeMillis() + 5000
        while (manager.activeNotifications.count { it.tag in tags } < 2 && System.currentTimeMillis() < until) Thread.sleep(50)
        val notifications = manager.activeNotifications.filter { it.tag in tags }
        assertEquals(2, notifications.size)
        val notification = notifications.first { it.tag == tags.first() }.notification
        assertEquals(R.drawable.ic_notification, notification.smallIcon.resId)
        assertEquals(title, notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(body, notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(body, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertEquals("user-notifications", notification.channelId)
        assertFalse(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertNotNull(notification.contentIntent)
    }

    @Test
    fun rejectsInvalidFieldsAndInactiveOwnersWithoutPosting() {
        for (args in listOf(
            JSONObject().put("title", "Title"),
            JSONObject().put("title", 3).put("body", "Body"),
            JSONObject().put("title", "Title").put("body", " \n"),
            JSONObject().put("title", JSONObject.NULL).put("body", "Body"),
        )) {
            val result = request(args)
            assertFalse(result.toString(), result.getBoolean("ok"))
            assertEquals("invalid_argument", result.getJSONObject("error").getString("code"))
        }
        val result = request(JSONObject().put("title", "Title").put("body", "Body"), "missing-owner")
        assertFalse(result.toString(), result.getBoolean("ok"))
        assertEquals("invalid_owner", result.getJSONObject("error").getString("code"))
        assertTrue(manager.activeNotifications.none { it.tag in tags })
    }

    @Test
    @LargeTest
    fun resolvesPersistedBotWithoutAnOpenProjectService() {
        val projectChats = KoinPlatform.getKoin().get<ProjectChats>()
        val preferences = app.getSharedPreferences("linux-projects", Context.MODE_PRIVATE)
        val previous = preferences.getString("items", null)
        val previousSelected = preferences.getString("selected-folder", null)
        try {
            runBlocking {
                if (projectChats.hasProject("persisted-bot").assertSuccess()) projectChats.delete("persisted-bot")
                projectChats.create("Persisted bot", "persisted-bot").assertSuccess()
            }
            val result = request(JSONObject().put("title", "Question").put("body", "Reply?").put("bot", "persisted-bot"))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertTrue(result.getJSONObject("result").getBoolean("posted"))
            val until = System.currentTimeMillis() + 5000
            while (manager.activeNotifications.none { it.tag == tags.last() } && System.currentTimeMillis() < until) Thread.sleep(50)
            assertTrue(manager.activeNotifications.any { it.tag == tags.last() })
        } finally {
            runBlocking {
                if (projectChats.hasProject("persisted-bot").assertSuccess()) projectChats.delete("persisted-bot")
            }
            preferences.edit().putString("items", previous).putString("selected-folder", previousSelected).commit()
        }
    }

    private fun request(args: JSONObject, requestOwner: String = owner): JSONObject {
        val id = UUID.randomUUID().toString()
        tags += "assistant-$id"
        return LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            socket.soTimeout = 15000
            val request = JSONObject().put("id", id).put("owner", requestOwner)
                .put("command", "notification").put("args", args).put("timeoutMs", 10000)
            socket.outputStream.write((request.toString() + "\n").toByteArray())
            socket.outputStream.flush()
            JSONObject(socket.inputStream.bufferedReader().readLine())
        }
    }
}
