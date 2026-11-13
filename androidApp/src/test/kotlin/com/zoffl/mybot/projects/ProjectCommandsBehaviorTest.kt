package com.zoffl.mybot.projects

import io.mockk.every

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.appJson

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.fixtures.conversationSession

import android.content.Context

import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import io.mockk.*
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import android.app.Application
import android.util.AtomicFile
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import java.io.File
import java.util.UUID
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.projects.FolderSessionIds
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.service.projects.ProjectCommands
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectManager
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectsState

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectCommandsBehaviorTest {
    @Test
    fun folderSessionBackupRecoveryKeepsExactAndNestedIdentitiesSeparateFromSiblings() {
        val sessions = File(RuntimeEnvironment.getApplication().cacheDir, "recovered-folder-sessions").apply { mkdirs() }
        val backup = File(sessions, "folders.json.bak")
        backup.writeText("""{"/projects/notes":"notes-session","/projects/notes/nested":"nested-session","/projects/notes-other":"sibling-session"}""")
        val ids = FolderSessionIds(sessions)
        assertEquals("notes-session", ids.forDirectory("/projects/notes").assertSuccess())
        assertEquals(setOf("notes-session", "nested-session"), ids.within("/projects/notes").assertSuccess().toSet())
        ids.removeDirectory("/projects/notes").assertSuccess()
        val restored = FolderSessionIds(sessions)
        assertTrue(restored.within("/projects/notes").assertSuccess().isEmpty())
        assertEquals(listOf("sibling-session"), restored.within("/projects/notes-other").assertSuccess())
        assertEquals("sibling-session", restored.forDirectory("/projects/notes-other").assertSuccess())
    }

    @Test
    fun scheduledSessionsKeepDistinctDirectoryMembershipAfterReloadAndDeletion() {
        val sessions = File(RuntimeEnvironment.getApplication().cacheDir, "scheduled-folder-sessions").apply { mkdirs() }
        val ids = FolderSessionIds(sessions)
        val manual = ids.forDirectory("/projects/notes").assertSuccess()
        val first = ids.createScheduled("/projects/notes").assertSuccess()
        val second = ids.createScheduled("/projects/notes").assertSuccess()
        val nested = ids.createScheduled("/projects/notes/nested").assertSuccess()
        val sibling = ids.createScheduled("/projects/notes-other").assertSuccess()
        assertEquals(5, setOf(manual, first, second, nested, sibling).size)
        val restored = FolderSessionIds(sessions)
        assertEquals(manual, restored.forDirectory("/projects/notes").assertSuccess())
        assertEquals(setOf(manual, first, second, nested), restored.within("/projects/notes").assertSuccess().toSet())
        restored.removeDirectory("/projects/notes").assertSuccess()
        val afterDeletion = FolderSessionIds(sessions)
        assertTrue(afterDeletion.within("/projects/notes").assertSuccess().isEmpty())
        assertEquals(listOf(sibling), afterDeletion.within("/projects/notes-other").assertSuccess())
    }

    @Before
    fun replaceAtomicFileWrites() {
        val rename = AtomicFile::class.java.getDeclaredMethod("rename", File::class.java, File::class.java)
            .apply { isAccessible = true }
        mockkStatic(AtomicFile::class)
        every { rename.invoke(null, any<File>(), any<File>()) } answers {
            Files.move(firstArg<File>().toPath(), secondArg<File>().toPath(), StandardCopyOption.REPLACE_EXISTING)
            null
        }
    }

    @After
    fun releaseAtomicFileMocks() {
        unmockkStatic(AtomicFile::class)
    }

    @Test
    fun commandsCreateListAndDeleteProjectsWithoutOpeningTheirChat() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val created = fixture.commands.command(buildJsonObject {
                put("operation", "create"); put("name", " Notes "); put("folder", " notes ")
            }).assertSuccess().getValue("project").jsonObject
            val id = created.getValue("id").jsonPrimitive.content
            assertEquals("Notes", created.getValue("name").jsonPrimitive.content)
            assertEquals("notes", created.getValue("folder").jsonPrimitive.content)
            assertEquals("/projects/notes", created.getValue("cwd").jsonPrimitive.content)
            assertEquals("notes", id)
            val stored = fixture.repository.state.value.projects.single()
            assertTrue(stored.id != id)
            assertEquals(stored.id, UUID.fromString(stored.id).toString())
            assertEquals(stored, ProjectStore(RuntimeEnvironment.getApplication(), fixture.storage).load().assertSuccess().projects.single())
            assertEquals(null, fixture.repository.state.value.selectedId)
            val marker = fixture.marker(stored)
            val listed = fixture.command("list").getValue("projects").jsonArray
            assertEquals(listOf(created), listed.toList())
            val deleted = fixture.command("delete", "id" to JsonPrimitive(id))
            assertEquals(JsonPrimitive(true), deleted["deleted"])
            assertEquals(JsonPrimitive(id), deleted["id"])
            assertFalse(marker.exists())
            assertTrue(fixture.repository.state.value.projects.isEmpty())
            assertTrue(fixture.command("list").getValue("projects").jsonArray.isEmpty())
            assertEquals(listOf("/projects/notes"), fixture.cancelledDirectories)
        }
    }

    @Test
    fun missingAndNonStringArgumentsCannotCreateOrDeleteProjects() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val invalid = listOf<JsonElement?>(null, JsonNull, JsonPrimitive(7), JsonPrimitive(true),
                JsonArray(emptyList()), JsonObject(emptyMap()))
            for (value in invalid) {
                for ((operation, field) in listOf("create" to "name", "create" to "folder", "delete" to "id")) {
                    val result = fixture.commands.command(buildJsonObject {
                        put("operation", operation)
                        if (operation == "create") {
                            if (field != "name") put("name", "Notes")
                            if (field != "folder") put("folder", "notes")
                        }
                        if (value != null) put(field, value)
                    }).assertFailure()
                    assertEquals("invalid_arguments", result.code)
                }
                val result = fixture.commands.command(buildJsonObject {
                    if (value != null) put("operation", value)
                }).assertFailure()
                assertEquals("invalid_arguments", result.code)
            }
            assertTrue(fixture.repository.state.value.projects.isEmpty())
            assertTrue(fixture.cancelledDirectories.isEmpty())
        }
    }

    @Test
    fun unknownOperationsAndProjectsDoNotChangeExistingProjects() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val project = fixture.repository.create("Notes", "notes").assertSuccess()
            val marker = fixture.marker(project)
            for (args in listOf(buildJsonObject { put("operation", "rename") },
                buildJsonObject { put("operation", "delete"); put("id", "missing-project") },
                buildJsonObject { put("operation", "delete"); put("id", project.id) })) {
                assertEquals("invalid_arguments", fixture.commands.command(args).assertFailure().code)
            }
            assertEquals(listOf(project), fixture.repository.state.value.projects)
            assertTrue(marker.isFile)
            assertTrue(fixture.cancelledDirectories.isEmpty())
        }
    }

    @Test
    fun invalidNamesAndDuplicateFoldersAreReportedWithoutChangingTheProject() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val existing = fixture.repository.create("Notes", "notes").assertSuccess()
            for ((name, folder) in listOf("" to "empty-name", "Unsafe" to "../outside", "Again" to "notes")) {
                assertEquals("invalid_arguments", fixture.commands.command(buildJsonObject {
                    put("operation", "create"); put("name", name); put("folder", folder)
                }).assertFailure().code)
            }
            assertEquals(listOf(existing), fixture.repository.state.value.projects)
        }
    }

    @Test
    fun failedScheduleDeletionPreservesFilesAndCanBeRetried() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val project = fixture.repository.create("Calendar", "calendar").assertSuccess()
            val marker = fixture.marker(project)
            fixture.cancelFailure = "Could not cancel scheduled work."
            assertEquals("Could not cancel scheduled work.", fixture.manager.delete(project.id).assertFailure())
            assertEquals(project, fixture.repository.project(project.id).assertSuccess())
            assertTrue(marker.isFile)
            fixture.cancelFailure = null
            fixture.manager.delete(project.id).assertSuccess()
            assertFalse(marker.exists())
            assertTrue(fixture.repository.state.value.projects.isEmpty())
            assertEquals(listOf("/projects/calendar", "/projects/calendar"), fixture.cancelledDirectories)
        }
    }

    @Test
    fun deletingAProjectPreservesSiblingFilesAndTheirNestedSessionIdentities() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val calendar = fixture.repository.create("Calendar", "calendar").assertSuccess()
            val notes = fixture.repository.create("Notes", "notes").assertSuccess()
            val removed = fixture.marker(calendar)
            val retained = fixture.marker(notes)
            val calendarSession = fixture.repository.forDirectory("/projects/calendar/nested").assertSuccess().id
            val notesSession = fixture.repository.forDirectory("/projects/notes/nested").assertSuccess().id
            val beforeDeletion = FolderSessionIds(fixture.storage.sessions)
            assertEquals(listOf(calendarSession), beforeDeletion.within("/projects/calendar").assertSuccess())
            assertEquals(listOf(notesSession), beforeDeletion.within("/projects/notes").assertSuccess())
            fixture.manager.delete(calendar.id).assertSuccess()
            assertFalse(removed.exists())
            assertTrue(retained.isFile)
            assertEquals(listOf(notes), fixture.repository.state.value.projects)
            val folders = FolderSessionIds(fixture.storage.sessions)
            assertTrue(folders.within("/projects/calendar").assertSuccess().isEmpty())
            assertEquals(listOf(notesSession), folders.within("/projects/notes").assertSuccess())
            assertFalse(folders.within("/projects/notes").assertSuccess().contains(calendarSession))
        }
    }

    @Test
    fun aMissingProjectFolderCanStillHaveItsStaleRecordRemoved() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val project = fixture.repository.create("Notes", "notes").assertSuccess()
            assertTrue(File(fixture.storage.projects, project.folder).delete())
            fixture.manager.delete(project.id).assertSuccess()
            assertTrue(fixture.repository.state.value.projects.isEmpty())
        }
    }

    @Test
    fun corruptFolderSessionsPreventDestructiveDeletion() = runTest {
        Fixture(testScheduler, corruptFolderSessions = true).use { fixture ->
            runCurrent()
            val project = fixture.repository.create("Notes", "notes").assertSuccess()
            val marker = fixture.marker(project)
            assertTrue(fixture.manager.delete(project.id).assertFailure().isNotBlank())
            assertTrue(marker.isFile)
            assertEquals(listOf(project), fixture.repository.state.value.projects)
            assertTrue(fixture.cancelledDirectories.isEmpty())
        }
    }

    @Test
    fun aCorruptStoredFolderCannotDeleteFilesOutsideTheProjectsRoot() = runTest {
        val corrupt = Project("corrupt-project", "Outside", "../outside")
        Fixture(testScheduler, storedProject = corrupt).use { fixture ->
            runCurrent()
            val outside = File(fixture.storage.root, "outside").apply { mkdirs() }
            val marker = File(outside, "preserved.txt").apply { writeText("Keep this file") }
            assertTrue(fixture.manager.delete(corrupt.id).assertFailure().isNotBlank())
            assertEquals("Keep this file", marker.readText())
            assertEquals(listOf(corrupt), fixture.repository.state.value.projects)
            assertTrue(fixture.cancelledDirectories.isEmpty())
        }
    }

    private class Fixture(
        scheduler: TestCoroutineScheduler,
        corruptFolderSessions: Boolean = false,
        storedProject: Project? = null,
    ) {
        private val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app)
        private val store = ProjectStore(app, storage)
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val reservations = mockk<AgentHostGateway> { coEvery { protectStorage(any()) } returns Result.Success("storage"); every { releaseStorage(any()) } returns Unit; every { prepareBackup() } returns Result.Success(Unit) }
        private val device = DeviceTestOwners(dispatcher).deviceControl
        val repository: StoredProjectRepository
        val sessions: ProjectChats
        val manager: ProjectManager
        val commands: ProjectCommands
        val cancelledDirectories = mutableListOf<String>()
        var cancelFailure: String? = null

        init {
            storage.prepare { Result.Success(Unit) }.assertSuccess()
            if (corruptFolderSessions) File(storage.sessions, "folders.json").writeText("{")
            if (storedProject != null) store.save(ProjectsState(projects = listOf(storedProject))).assertSuccess()
            repository = StoredProjectRepository(store, ChatIdentityStore(app), storage)
            sessions = ProjectChats(repository = repository, host = reservations, registry = ProjectSessionRegistry(createSession = mockk<ConversationSessionFactory> { every { this@mockk.invoke(any()) } answers {
                val location = firstArg<SessionLocation>()
                conversationSession(origin = location.origin, savedId = location.id, directory = location.directory, cwd = location.cwd, deviceControl = device,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
                Result.Failure("Offline runtime")

            }
        })
            } }, dispatcher = dispatcher),  dispatcher = dispatcher)
            manager = ProjectManager(sessions, repository, mockk<ScheduleTasks> { coEvery { this@mockk.deleteForDirectory(any()) } coAnswers {
                val cwd = firstArg<String>()
                cancelledDirectories.add(cwd)
                cancelFailure?.let { Result.Failure(it) } ?: Result.Success(Unit)
            } })
            commands = ProjectCommands(manager)
        }

        suspend fun command(operation: String, vararg arguments: Pair<String, JsonElement>): JsonObject =
            commands.command(buildJsonObject {
                put("operation", operation)
                arguments.forEach { (key, value) -> put(key, value) }
            }).assertSuccess()

        fun marker(project: Project) = File(store.directory(project).assertSuccess(), "preserved.txt").apply { writeText(project.name) }

        suspend fun <T> use(action: suspend (Fixture) -> T): T = try { action(this) } finally { close() }

        suspend fun close() { sessions.close() }
    }
}
