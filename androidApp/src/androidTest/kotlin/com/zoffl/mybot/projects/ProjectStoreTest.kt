package com.zoffl.mybot.projects

import com.zoffl.mybot.runtime.AgentStorage
import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import android.system.Os
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectStoreTest {
    @Test
    fun deletionDoesNotFollowLinksOutsideTheBotFolder() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(base.cacheDir, "project-links-${System.nanoTime()}").apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getFilesDir() = directory
        }
        val outside = File(directory, "outside").apply { mkdirs() }
        val marker = File(outside, "keep").apply { writeText("keep") }
        try {
            val store = ProjectStore(context, "test-project-links", AgentStorage(context.filesDir))
            val bot = store.create("Bot", "bot", ProjectsState())
            Os.symlink(outside.path, File(store.directory(bot), "link").path)
            store.deleteDirectory(bot)
            assertEquals("keep", marker.readText())
            val linked = bot.copy(folder = "linked")
            Os.symlink(outside.path, File(directory, "test-project-links/linked").path)
            assertTrue(runCatching { store.deleteDirectory(linked) }.isFailure)
            assertEquals("keep", marker.readText())
            File(directory, "test-project-links/linked").delete()
            assertTrue(runCatching { store.deleteDirectory(bot.copy(folder = "..")) }.isFailure)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun projectsKeepSeparateFoldersAndSessionIdsAcrossReloads() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val token = "projects-${System.nanoTime()}"
        val directory = File(base.cacheDir, token)
        val context = object : ContextWrapper(base) {
            override fun getFilesDir() = directory
            override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences("$token-$name", mode)
        }
        try {
            val store = ProjectStore(context, storage = AgentStorage(context.filesDir))
            val first = store.create(" First ", " first ", ProjectsState()).copy(sessionId = "first-session")
            val second = store.create("Second", "second", ProjectsState(listOf(first))).copy(sessionId = "second-session")
            val state = ProjectsState(listOf(first, second), first.id)
            File(store.directory(first), "note.txt").writeText("project file")
            assertTrue(store.directory(first) != store.directory(second))
            store.save(state)
            assertEquals(state, ProjectStore(context, storage = AgentStorage(context.filesDir)).load())
            assertEquals("First", first.name)
            store.save(state.copy(projects = listOf(first.copy(sessionId = null), second)))
            val cleared = ProjectStore(context, storage = AgentStorage(context.filesDir)).load()
            assertEquals(null, cleared.selected?.sessionId)
            assertEquals("second-session", cleared.projects[1].sessionId)
            assertEquals("project file", File(store.directory(first), "note.txt").readText())
            for (folder in listOf("", ".", "..", "../outside", "a/b", "a\\b", "first")) {
                assertTrue(runCatching { store.create("Invalid", folder, state) }.isFailure)
            }
        } finally {
            context.getSharedPreferences("projects", Context.MODE_PRIVATE).edit().clear().commit()
            directory.deleteRecursively()
        }
    }
}
