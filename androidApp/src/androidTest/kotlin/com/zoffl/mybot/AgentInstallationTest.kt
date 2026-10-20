package com.zoffl.mybot

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.monitor.RamReading
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Comparator
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentInstallationTest {
    @Test
    fun aFreshInstallationCanOpenAndReopenChatWithoutLosingWorkspaceFiles() = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val directory = File(application.cacheDir, "installation-${UUID.randomUUID()}")
        assertTrue(directory.mkdirs())
        val isolated = object : Application() {
            init {
                attachBaseContext(application)
            }

            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
        }
        val note = File(isolated.filesDir, "linux/data/workspace/notes.txt").apply {
            parentFile!!.mkdirs()
            writeText("Keep my workspace notes")
        }
        val sessionId = UUID.randomUUID().toString()
        val monitor = ProcessMonitor()
        var session: ConversationSession? = null
        DeviceControl.start(application)
        suspend fun awaitStopped() = withTimeout(15_000) {
            while (monitor.load().pi != RamReading.Stopped) delay(50)
        }
        try {
            val first = ConversationSession(isolated, sessionId = sessionId)
            session = first
            val opened = withTimeout(90_000) { first.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(opened.error, ChatPhase.Ready, opened.phase)
            assertTrue(opened.messages.isEmpty())
            assertTrue("Opening chat must start the bundled agent", monitor.load().pi is RamReading.Resident)
            assertEquals("Keep my workspace notes", note.readText())

            first.close()
            awaitStopped()
            val second = ConversationSession(isolated, sessionId = sessionId)
            session = second
            val reopened = withTimeout(60_000) { second.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }

            assertEquals(reopened.error, ChatPhase.Ready, reopened.phase)
            assertTrue(reopened.messages.isEmpty())
            assertEquals("Keep my workspace notes", note.readText())
        } finally {
            session?.close()
            try {
                awaitStopped()
            } finally {
                DeviceControl.start(application)
                Files.walk(directory.toPath()).use { paths ->
                    paths.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.forEach { it.toFile().setWritable(true) }
                }
                Files.walk(directory.toPath()).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
                }
            }
        }
    }
}
