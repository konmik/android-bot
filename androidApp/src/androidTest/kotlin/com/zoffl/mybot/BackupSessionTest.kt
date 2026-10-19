package com.zoffl.mybot

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.backup.BackupBusyException
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.projects.ProjectSessions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupSessionTest {
    @Test
    fun backupRejectsOtherBackupsAndPreventsPromptsUntilItFinishes() = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val sessions = ProjectSessions(application)
        try {
            val state = withTimeout(60_000) { sessions.state.first { it.phase != ChatPhase.Starting } }
            assertEquals(state.error, ChatPhase.Ready, state.phase)
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val backup = async {
                sessions.backup {
                    entered.complete(Unit)
                    finish.await()
                    "verified.zip"
                }
            }
            try {
                withTimeout(10_000) { entered.await() }
                sessions.send("This prompt must not run during backup")
                assertEquals(ChatPhase.Ready, sessions.state.value.phase)
                val rejected = runCatching { sessions.backup { error("A second backup must not run") } }.exceptionOrNull()
                assertTrue(rejected is BackupBusyException)
            } finally {
                finish.complete(Unit)
            }
            assertEquals("verified.zip", backup.await())
            assertEquals("next.zip", sessions.backup { "next.zip" })
            assertTrue(runCatching { sessions.backup { error("Upload failed") } }.isFailure)
            assertEquals("retry.zip", sessions.backup { "retry.zip" })
        } finally {
            sessions.close()
        }
    }
}
