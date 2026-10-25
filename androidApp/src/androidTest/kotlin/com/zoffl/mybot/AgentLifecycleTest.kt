package com.zoffl.mybot

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.IBinder
import android.os.Process
import android.system.Os
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.backup.BackupBusyException
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.settings.ProviderModelsClient
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLifecycleTest {
    private val application get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    @Test
    fun settingsSelectsTheDefaultBeforeTheFirstConversationStarts() = runBlocking {
        DeviceControl.start(application)
        val token = "pi-lazy-start-${UUID.randomUUID()}"
        val directory = File(application.cacheDir, token)
        val preferenceNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val isolated = object : Application() {
            init { attachBaseContext(application) }
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val isolatedName = "$token-$name"
                preferenceNames.add(isolatedName)
                return application.getSharedPreferences(isolatedName, mode)
            }
        }
        val sessions = ProjectSessions(isolated)
        val providers = ProviderModelsClient(isolated, context = sessions::providerContext)
        try {
            val context = withTimeout(90_000) { sessions.providerContext() }
            assertEquals(sessions.chatSessionId, context.sessionId)
            assertEquals("/workspace", context.cwd)
            assertEquals(ChatPhase.NotStarted, sessions.state.value.phase)
            assertEquals(ChatPhase.NotStarted, sessions.lifecycle.value)
            val sessionFiles = File(isolated.filesDir, "linux/data/sessions")
            assertFalse(sessionFiles.walkTopDown().any { it.name == "session.sqlite" })
            val catalog = withTimeout(90_000) { providers.load() }
            val model = catalog.displayModels.first {
                it.provider == "deepseek" && it.modelId == "deepseek-flash"
            }.ref
            providers.setDefault(model)
            assertEquals(ChatPhase.NotStarted, sessions.state.value.phase)
            assertFalse(sessionFiles.walkTopDown().any { it.name == "session.sqlite" })
            providers.close()
            sessions.select(null)
            assertEquals(model, ready(sessions).model)
            assertTrue(sessionFiles.walkTopDown().any { it.name == "session.sqlite" })
        } finally {
            providers.close()
            sessions.close()
            withTimeout(15_000) {
                while (piProcesses().isNotEmpty()) delay(50)
            }
            preferenceNames.forEach { application.deleteSharedPreferences(it) }
            check(directory.deleteRecursively()) { "Could not remove the test runtime." }
        }
    }

    @Test
    fun sharesOneProcessRetainsBackgroundWorkAndSelectedConversationAfterIdle() = runBlocking {
        val sessions = ProjectSessions(application, idleTimeoutMillis = 3_000)
        val token = UUID.randomUUID().toString()
        val firstFolder = "lifecycle-first-$token"
        val secondFolder = "lifecycle-second-$token"
        val firstDirectory = File(application.filesDir, "linux/data/projects/$firstFolder")
        val started = File(firstDirectory, "started")
        val finished = File(firstDirectory, "finished")
        try {
            sessions.select(null)
            ready(sessions)
            val first = sessions.create("Lifecycle first", firstFolder)
            ready(sessions)
            val firstSessionId = sessions.state.value.sessionId
            val prompt = "Use bash to run exactly this command in the current directory: printf started > started; sleep 15; printf finished > finished. Then reply only LIFECYCLE_DONE."
            sessions.send(prompt)
            until { started.isFile }
            val process = piProcesses().single()
            val second = sessions.create("Lifecycle second", secondFolder)
            val secondState = ready(sessions)
            assertTrue("A new project must have separate history.", secondState.messages.isEmpty())
            assertEquals("Projects must share one Pi process.", listOf(process), piProcesses())
            assertEquals(ChatPhase.Responding, sessions.lifecycle.value)
            var backupBlocked = false
            try {
                sessions.backup { "unexpected backup" }
            } catch (_: BackupBusyException) {
                backupBlocked = true
            }
            assertTrue("Backup must reject a busy project that is not selected.", backupBlocked)
            delay(4_000)
            assertFalse("The tool must still be running after the idle timeout.", finished.exists())
            assertEquals("Busy work must keep its Pi process.", listOf(process), piProcesses())
            until { finished.isFile }
            sessions.select(first)
            val completed = ready(sessions)
            assertEquals(firstSessionId, completed.sessionId)
            assertTrue("Background work must finish in its original chat.", completed.messages.any {
                it.role == ChatRole.Assistant && it.text.contains("LIFECYCLE_DONE")
            })
            delay(4_000)
            assertEquals("The selected conversation must keep its Pi process after the idle timeout.", listOf(process), piProcesses())
            assertEquals("Idle time must keep the displayed history.", completed.messages, sessions.state.value.messages)
            assertEquals(ChatPhase.Ready, sessions.state.value.phase)
            sessions.send("Reply only RESTORED_OK.")
            val restored = withTimeout(90_000) {
                sessions.state.first { state ->
                    state.phase == ChatPhase.Failed || state.phase == ChatPhase.Ready && state.messages.any {
                        it.role == ChatRole.Assistant && it.text.contains("RESTORED_OK")
                    }
                }
            }
            assertEquals(restored.error, ChatPhase.Ready, restored.phase)
            assertEquals(firstSessionId, restored.sessionId)
            assertTrue("The first prompt after restoration must be delivered.", restored.messages.any {
                it.role == ChatRole.User && it.text == "Reply only RESTORED_OK."
            })
            assertTrue("Restoration must retain the previous conversation.", restored.messages.any {
                it.role == ChatRole.User && it.text == prompt
            })
            sessions.select(second)
            assertTrue("The second project's history must remain separate.", ready(sessions).messages.isEmpty())
            sessions.select(first)
            ready(sessions)
            sessions.clear()
            val cleared = ready(sessions)
            assertTrue("Clear must start an empty conversation.", cleared.messages.isEmpty())
            assertTrue(firstSessionId != cleared.sessionId)
            sessions.select(second)
            assertTrue(ready(sessions).messages.isEmpty())
        } finally {
            sessions.close()
        }
        until { piProcesses().isEmpty() }
    }

    @Test
    fun selectedConversationAndHostStayOpenAcrossIdleSwitchAndClear() = runBlocking {
        DeviceControl.start(application)
        val token = "pi-lifetime-${UUID.randomUUID()}"
        val directory = File(application.cacheDir, token)
        val preferenceNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val isolated = object : Application() {
            init { attachBaseContext(application) }
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val isolatedName = "$token-$name"
                preferenceNames.add(isolatedName)
                return application.getSharedPreferences(isolatedName, mode)
            }
        }
        val sessions = ProjectSessions(isolated, idleTimeoutMillis = 1_000)
        try {
            sessions.select(null)
            val initial = ready(sessions)
            val process = piProcesses().single()
            val initialModel = checkNotNull(initial.model)
            delay(1_500)
            sessions.selectModel(initialModel)
            assertEquals(initial.sessionId, sessions.state.value.sessionId)
            assertEquals(initialModel, sessions.state.value.model)
            assertEquals(listOf(process), piProcesses())
            val first = sessions.create("First", "first")
            val firstState = ready(sessions)
            val second = sessions.create("Second", "second")
            ready(sessions)
            delay(1_500)
            sessions.select(first)
            val returned = ready(sessions)
            assertEquals(firstState.sessionId, returned.sessionId)
            assertEquals(listOf(process), piProcesses())
            sessions.clear()
            val cleared = ready(sessions)
            assertTrue(cleared.messages.isEmpty())
            assertTrue(firstState.sessionId != cleared.sessionId)
            assertEquals(listOf(process), piProcesses())
            sessions.select(second)
            ready(sessions)
            delay(1_500)
            sessions.selectModel(checkNotNull(sessions.state.value.model))
            assertEquals(listOf(process), piProcesses())
        } finally {
            sessions.close()
            withTimeout(15_000) {
                while (piProcesses().isNotEmpty()) delay(50)
            }
            preferenceNames.forEach { application.deleteSharedPreferences(it) }
            check(directory.deleteRecursively()) { "Could not remove the test runtime." }
        }
    }

    @Test
    fun foregroundServiceFinishesWorkAfterActivityCloses() = runBlocking {
        val context = application
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val intent = Intent(context, SessionService::class.java)
        val connected = CompletableDeferred<ProjectSessions>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                connected.complete((service as SessionService.SessionBinder).session)
            }

            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val scenario = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var bound = false
        try {
            bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            assertTrue(bound)
            val sessions = withTimeout(30_000) { connected.await() }
            sessions.select(null)
            ready(sessions)
            val folder = "lifecycle-service-${UUID.randomUUID()}"
            sessions.create("Lifecycle service", folder)
            ready(sessions)
            val directory = File(context.filesDir, "linux/data/projects/$folder")
            sessions.send("Use bash to run exactly: printf started > started; sleep 8; printf finished > finished. Then reply only BACKGROUND_DONE.")
            until { File(directory, "started").isFile }
            val process = piProcesses().single()
            scenario.close()
            assertTrue("The foreground notification must remain after activity closure.",
                context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == 1 })
            assertEquals(listOf(process), piProcesses())
            until { File(directory, "finished").isFile }
            val completed = ready(sessions)
            assertTrue("The service must finish the response after activity closure.", completed.messages.any {
                it.role == ChatRole.Assistant && it.text.contains("BACKGROUND_DONE")
            })
        } finally {
            scenario.close()
            if (bound) context.unbindService(connection)
            context.stopService(intent)
        }
        until { piProcesses().isEmpty() }
    }

    private suspend fun ready(sessions: ProjectSessions): ChatState = withTimeout(90_000) {
        sessions.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed }.also {
            assertEquals(it.error, ChatPhase.Ready, it.phase)
        }
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(90_000) {
        while (!condition()) delay(100)
    }

    private fun piProcesses(): List<Int> = File("/proc").listFiles().orEmpty().mapNotNull { directory ->
        val pid = directory.name.toIntOrNull() ?: return@mapNotNull null
        runCatching {
            if (Os.stat(directory.path).st_uid != Process.myUid()) return@runCatching null
            val arguments = File(directory, "cmdline").readText().split('\u0000')
            pid.takeIf { arguments.firstOrNull()?.substringAfterLast('/') == "node" &&
                arguments.any { it == "/opt/mybot/host.mjs" || it == "/opt/mybot/worker.mjs" } }
        }.getOrNull()
    }.sorted()
}
