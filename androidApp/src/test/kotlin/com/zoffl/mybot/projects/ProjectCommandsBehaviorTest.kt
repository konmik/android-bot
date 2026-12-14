package com.zoffl.mybot.projects

import com.zoffl.mybot.stateful.chat.ConversationSessionFactory
import io.mockk.every

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.appJson

import com.zoffl.mybot.util.captureResult


import android.content.Context

import com.zoffl.mybot.gateway.runtime.AgentSessionId
import io.mockk.*
import android.app.Application
import android.util.AtomicFile
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import java.io.File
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
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectsState

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectCommandsBehaviorTest {
    @Test
    fun folderSessionBackupRecoveryKeepsExactAndNestedIdentitiesSeparateFromSiblings() {
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app).also { it.prepare { Result.Success(Unit) }.assertSuccess() }
        val backup = File(storage.sessions, "folders.json.bak")
        backup.writeText("""{"/projects/notes":"notes-session","/projects/notes/nested":"nested-session","/projects/notes-other":"sibling-session"}""")
        val ids = ProjectStore(app, storage)
        assertEquals("notes-session", ids.ensureFolderSessionId("/projects/notes").assertSuccess())
        assertEquals(setOf("notes-session", "nested-session"), ids.folderSessionIdsWithin("/projects/notes").assertSuccess().toSet())
        ids.removeFolderSessionIds("/projects/notes").assertSuccess()
        val restored = ProjectStore(app, storage)
        assertTrue(restored.folderSessionIdsWithin("/projects/notes").assertSuccess().isEmpty())
        assertEquals(listOf("sibling-session"), restored.folderSessionIdsWithin("/projects/notes-other").assertSuccess())
        assertEquals("sibling-session", restored.ensureFolderSessionId("/projects/notes-other").assertSuccess())
    }

    @Test
    fun folderSessionsReuseTheirIdentityAfterReloadAndDeletionPreservesSiblings() {
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app).also { it.prepare { Result.Success(Unit) }.assertSuccess() }
        val ids = ProjectStore(app, storage)
        val manual = ids.ensureFolderSessionId("/projects/notes").assertSuccess()
        assertEquals(manual, ids.ensureFolderSessionId("/projects/notes").assertSuccess())
        val nested = ids.ensureFolderSessionId("/projects/notes/nested").assertSuccess()
        val sibling = ids.ensureFolderSessionId("/projects/notes-other").assertSuccess()
        val restored = ProjectStore(app, storage)
        assertEquals(manual, restored.ensureFolderSessionId("/projects/notes").assertSuccess())
        assertEquals(setOf(manual, nested), restored.folderSessionIdsWithin("/projects/notes").assertSuccess().toSet())
        restored.removeFolderSessionIds("/projects/notes").assertSuccess()
        val afterDeletion = ProjectStore(app, storage)
        assertTrue(afterDeletion.folderSessionIdsWithin("/projects/notes").assertSuccess().isEmpty())
        assertEquals(listOf(sibling), afterDeletion.folderSessionIdsWithin("/projects/notes-other").assertSuccess())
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
            val created = fixture.projectCommand(buildJsonObject {
                put("operation", "create"); put("name", " Notes "); put("folder", " notes ")
            }).assertSuccess().jsonObject.getValue("project").jsonObject
            val id = created.getValue("id").jsonPrimitive.content
            assertEquals("Notes", created.getValue("name").jsonPrimitive.content)
            assertEquals("notes", created.getValue("folder").jsonPrimitive.content)
            assertEquals("/projects/notes", created.getValue("cwd").jsonPrimitive.content)
            assertEquals("notes", id)
            val stored = fixture.projects.state.value.projects.projects.single()
            assertEquals(stored.folder, id)
            assertEquals(stored, ProjectStore(RuntimeEnvironment.getApplication(), fixture.storage).load().assertSuccess().projects.single())
            assertEquals(null, fixture.projects.state.value.projects.selectedFolder)
            val marker = fixture.marker(stored)
            val listed = fixture.command("list").getValue("projects").jsonArray
            assertEquals(listOf(created), listed.toList())
            val deleted = fixture.command("delete", "id" to JsonPrimitive(id))
            assertEquals(JsonPrimitive(true), deleted["deleted"])
            assertEquals(JsonPrimitive(id), deleted["id"])
            assertFalse(marker.exists())
            assertTrue(fixture.projects.state.value.projects.projects.isEmpty())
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
                    val result = fixture.projectCommand(buildJsonObject {
                        put("operation", operation)
                        if (operation == "create") {
                            if (field != "name") put("name", "Notes")
                            if (field != "folder") put("folder", "notes")
                        }
                        if (value != null) put(field, value)
                    }).assertFailure()
                    assertEquals("invalid_arguments", result.code)
                }
                val result = fixture.projectCommand(buildJsonObject {
                    if (value != null) put("operation", value)
                }).assertFailure()
                assertEquals("invalid_arguments", result.code)
            }
            assertTrue(fixture.projects.state.value.projects.projects.isEmpty())
            assertTrue(fixture.cancelledDirectories.isEmpty())
        }
    }

    @Test
    fun unknownOperationsAndProjectsDoNotChangeExistingProjects() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val project = fixture.projects.create("Notes", "notes").assertSuccess()
            val marker = fixture.marker(project)
            for (args in listOf(buildJsonObject { put("operation", "rename") },
                buildJsonObject { put("operation", "delete"); put("id", "missing-project") },
                buildJsonObject { put("operation", "delete"); put("id", project.name) })) {
                assertEquals("invalid_arguments", fixture.projectCommand(args).assertFailure().code)
            }
            assertEquals(listOf(project), fixture.projects.state.value.projects.projects)
            assertTrue(marker.isFile)
            assertTrue(fixture.cancelledDirectories.isEmpty())
        }
    }

    @Test
    fun invalidNamesAndDuplicateFoldersAreReportedWithoutChangingTheProject() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val existing = fixture.projects.create("Notes", "notes").assertSuccess()
            for ((name, folder) in listOf("" to "empty-name", "Unsafe" to "../outside", "Again" to "notes")) {
                assertEquals("invalid_arguments", fixture.projectCommand(buildJsonObject {
                    put("operation", "create"); put("name", name); put("folder", folder)
                }).assertFailure().code)
            }
            assertEquals(listOf(existing), fixture.projects.state.value.projects.projects)
        }
    }

    @Test
    fun failedScheduleDeletionPreservesFilesAndCanBeRetried() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val project = fixture.projects.create("Calendar", "calendar").assertSuccess()
            val marker = fixture.marker(project)
            fixture.cancelFailure = "Could not cancel scheduled work."
            assertEquals("Could not cancel scheduled work.", fixture.deleteCommand(project.folder).assertFailure().message)
            assertEquals(project, fixture.projects.project(project.folder).assertSuccess())
            assertTrue(marker.isFile)
            fixture.cancelFailure = null
            fixture.deleteCommand(project.folder).assertSuccess()
            assertFalse(marker.exists())
            assertTrue(fixture.projects.state.value.projects.projects.isEmpty())
            assertEquals(listOf("/projects/calendar", "/projects/calendar"), fixture.cancelledDirectories)
        }
    }

    @Test
    fun deletingAProjectPreservesSiblingFilesAndTheirNestedSessionIdentities() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val calendar = fixture.projects.create("Calendar", "calendar").assertSuccess()
            val notes = fixture.projects.create("Notes", "notes").assertSuccess()
            val removed = fixture.marker(calendar)
            val retained = fixture.marker(notes)
            val calendarSession = fixture.projects.forDirectory("/projects/calendar/nested").assertSuccess().id
            val notesSession = fixture.projects.forDirectory("/projects/notes/nested").assertSuccess().id
            val beforeDeletion = ProjectStore(RuntimeEnvironment.getApplication(), fixture.storage)
            assertEquals(listOf(calendarSession), beforeDeletion.folderSessionIdsWithin("/projects/calendar").assertSuccess())
            assertEquals(listOf(notesSession), beforeDeletion.folderSessionIdsWithin("/projects/notes").assertSuccess())
            fixture.deleteCommand(calendar.folder).assertSuccess()
            assertFalse(removed.exists())
            assertTrue(retained.isFile)
            assertEquals(listOf(notes), fixture.projects.state.value.projects.projects)
            val folders = ProjectStore(RuntimeEnvironment.getApplication(), fixture.storage)
            assertTrue(folders.folderSessionIdsWithin("/projects/calendar").assertSuccess().isEmpty())
            assertEquals(listOf(notesSession), folders.folderSessionIdsWithin("/projects/notes").assertSuccess())
            assertFalse(folders.folderSessionIdsWithin("/projects/notes").assertSuccess().contains(calendarSession))
        }
    }

    @Test
    fun aMissingProjectFolderCanStillHaveItsStaleRecordRemoved() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val project = fixture.projects.create("Notes", "notes").assertSuccess()
            assertTrue(File(fixture.storage.projects, project.folder).delete())
            fixture.deleteCommand(project.folder).assertSuccess()
            assertTrue(fixture.projects.state.value.projects.projects.isEmpty())
        }
    }

    @Test
    fun corruptFolderSessionsPreventDestructiveDeletion() = runTest {
        Fixture(testScheduler, corruptFolderSessions = true).use { fixture ->
            runCurrent()
            val project = fixture.projects.create("Notes", "notes").assertSuccess()
            val marker = fixture.marker(project)
            assertTrue(fixture.deleteCommand(project.folder).assertFailure().message.isNotBlank())
            assertTrue(marker.isFile)
            assertEquals(listOf(project), fixture.projects.state.value.projects.projects)
            assertTrue(fixture.cancelledDirectories.isEmpty())
        }
    }

    @Test
    fun aCorruptStoredFolderCannotDeleteFilesOutsideTheProjectsRoot() = runTest {
        val corrupt = Project("Outside", "../outside")
        Fixture(testScheduler, storedProject = corrupt).use { fixture ->
            runCurrent()
            val outside = File(fixture.storage.root, "outside").apply { mkdirs() }
            val marker = File(outside, "preserved.txt").apply { writeText("Keep this file") }
            assertTrue(fixture.deleteCommand(corrupt.folder).assertFailure().message.isNotBlank())
            assertEquals("Keep this file", marker.readText())
            assertEquals(listOf(corrupt), fixture.projects.state.value.projects.projects)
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
        private val device = DeviceTestOwners(dispatcher).deviceControl
        private val host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any(), any()) } returns Result.Failure("Offline runtime")
        }
        private val lock = ProjectLock()
        private val registry = ProjectSessionRegistry(ConversationSessionFactory(host, device, dispatcher), dispatcher, mockk(), lock)
        val projects: ProjectChats
        private val router: DeviceCommandRouter
        private val owner: String
        val cancelledDirectories = mutableListOf<String>()
        var cancelFailure: String? = null

        init {
            storage.prepare { Result.Success(Unit) }.assertSuccess()
            if (corruptFolderSessions) File(storage.sessions, "folders.json").writeText("{")
            if (storedProject != null) store.save(ProjectsState(projects = listOf(storedProject))).assertSuccess()
            projects = ProjectChats(store, lock, registry, dispatcher)
            val schedules = mockk<ScheduleTasks> {
                coEvery { this@mockk.deleteForDirectory(any()) } coAnswers {
                    val cwd = firstArg<String>()
                    cancelledDirectories.add(cwd)
                    cancelFailure?.let { Result.Failure(it) } ?: Result.Success(Unit)
                }
            }
            owner = device.register(DisplayPolicy.VirtualOnly)
            router = DeviceCommandRouter(mockk(), mockk(), store, projects, schedules, device, mockk())
        }

        suspend fun projectCommand(arguments: JsonObject) =
            router.execute(DeviceRequest("project-command", owner, "projects", arguments))

        suspend fun deleteCommand(folder: String) =
            projectCommand(buildJsonObject { put("operation", "delete"); put("id", folder) })

        suspend fun command(operation: String, vararg arguments: Pair<String, JsonElement>): JsonObject =
            projectCommand(buildJsonObject {
                put("operation", operation)
                arguments.forEach { (key, value) -> put(key, value) }
            }).assertSuccess().jsonObject

        fun marker(project: Project) = File(store.directory(project).assertSuccess(), "preserved.txt").apply { writeText(project.name) }

        suspend fun <T> use(action: suspend (Fixture) -> T): T = try { action(this) } finally { close() }

        suspend fun close() { projects.unload().assertSuccess() }
    }
}
