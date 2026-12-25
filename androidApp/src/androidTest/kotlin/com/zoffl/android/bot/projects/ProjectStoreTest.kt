package com.zoffl.android.bot.projects

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot

class ProjectStoreTest {
    @Test
    fun deletionDoesNotFollowLinksOutsideTheBotFolder(): Unit = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(base.cacheDir, "project-links-${System.nanoTime()}").apply { mkdirs() }
        val context = spyk(ContextWrapper(base)).apply {
            every { filesDir } answers { directory }
        }
        val outside = File(directory, "outside").apply { mkdirs() }
        val marker = File(outside, "keep").apply { writeText("keep") }
        try {
            val storage = AgentStorage(context, mockDispatchers(Dispatchers.IO))
            val store = ProjectStore(context, storage, mockDispatchers(Dispatchers.IO))
            val bot = store.create("Bot", "bot", emptySet()).assertSuccess()
            Os.symlink(outside.path, File(storage.projectsDirectory(), "${bot.folder}/link").path)
            store.deleteDirectory(bot.folder).assertSuccess()
            assertEquals("keep", marker.readText())
            Os.symlink(outside.path, File(directory, "linux/data/projects/linked").path)
            store.deleteDirectory("linked").assertFailure()
            assertEquals("keep", marker.readText())
            File(directory, "linux/data/projects/linked").delete()
            store.deleteDirectory("..").assertFailure()
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun projectsKeepSeparateFoldersAndSessionIdsAcrossReloads() = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val token = "projects-${System.nanoTime()}"
        val directory = File(base.cacheDir, token)
        val context = spyk(ContextWrapper(base)).apply {
            every { filesDir } answers { directory }
            every { getSharedPreferences(any(), any()) } answers { val name = arg<String>(0); val mode = arg<Int>(1); base.getSharedPreferences("$token-$name", mode) }
        }
        try {
            val storage = AgentStorage(context, mockDispatchers(Dispatchers.IO))
            val store = ProjectStore(context, storage, mockDispatchers(Dispatchers.IO))
            val first = store.create(" First ", " first ", emptySet()).assertSuccess().copy(sessionId = "first-session")
            val second = store.create("Second", "second", setOf(first.folder)).assertSuccess().copy(sessionId = "second-session")
            val state = StoredProjectsSnapshot(listOf(first, second), first.folder)
            val firstDirectory = File(storage.projectsDirectory(), first.folder)
            val secondDirectory = File(storage.projectsDirectory(), second.folder)
            File(firstDirectory, "note.txt").writeText("project file")
            assertTrue(firstDirectory != secondDirectory)
            store.save(state).assertSuccess()
            assertEquals(state, ProjectStore(context, AgentStorage(context, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).load().assertSuccess())
            assertEquals("First", first.name)
            store.save(state.copy(projects = listOf(first.copy(sessionId = null), second))).assertSuccess()
            val preserved = ProjectStore(context, AgentStorage(context, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).load().assertSuccess()
            assertEquals("first-session", preserved.projects.single { it.folder == preserved.selectedFolder }.sessionId)
            assertEquals("second-session", preserved.projects[1].sessionId)
            assertEquals("project file", File(firstDirectory, "note.txt").readText())
            val existingFolders = state.projects.map { it.folder }.toSet()
            for (folder in listOf("", ".", "..", "../outside", "a/b", "a\\b", "first")) {
                store.create("Invalid", folder, existingFolders).assertFailure()
            }
        } finally {
            context.getSharedPreferences("linux-projects", Context.MODE_PRIVATE).edit().clear().commit()
            directory.deleteRecursively()
        }
    }
}
