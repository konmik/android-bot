package com.zoffl.mybot.projects

import android.app.Application
import android.util.AtomicFile
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.decodeDeviceRequest
import com.zoffl.mybot.gateway.device.encodeDeviceResponse
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.projects.StoredProject
import com.zoffl.mybot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectCommandsBehaviorTest {
    @Test
    fun folderSessionBackupRecoveryKeepsExactAndNestedIdentitiesSeparateFromSiblings() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val storage = AgentStorage(app, dispatcher).also { it.prepare().assertSuccess() }
        val backup = File(storage.sessionsDirectory(), "folders.json.bak")
        backup.writeText("""{"/projects/notes":"notes-session","/projects/notes/nested":"nested-session","/projects/notes-other":"sibling-session"}""")
        val ids = ProjectStore(app, storage, dispatcher)
        assertEquals("notes-session", ids.ensureSessionIdForCwd("/projects/notes").assertSuccess())
        assertEquals("nested-session", ids.sessionIdForCwd("/projects/notes/nested").assertSuccess())
        ids.removeFolderSessionIds("/projects/notes").assertSuccess()
        val restored = ProjectStore(app, storage, dispatcher)
        assertNull(restored.sessionIdForCwd("/projects/notes").assertSuccess())
        assertNull(restored.sessionIdForCwd("/projects/notes/nested").assertSuccess())
        assertEquals("sibling-session", restored.sessionIdForCwd("/projects/notes-other").assertSuccess())
        assertEquals("sibling-session", restored.ensureSessionIdForCwd("/projects/notes-other").assertSuccess())
    }

    @Test
    fun folderSessionsReuseTheirIdentityAfterReloadAndDeletionPreservesSiblings() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val storage = AgentStorage(app, dispatcher).also { it.prepare().assertSuccess() }
        val ids = ProjectStore(app, storage, dispatcher)
        val manual = ids.ensureSessionIdForCwd("/projects/notes").assertSuccess()
        assertEquals(manual, ids.ensureSessionIdForCwd("/projects/notes").assertSuccess())
        val nested = ids.ensureSessionIdForCwd("/projects/notes/nested").assertSuccess()
        val sibling = ids.ensureSessionIdForCwd("/projects/notes-other").assertSuccess()
        val restored = ProjectStore(app, storage, dispatcher)
        assertEquals(manual, restored.ensureSessionIdForCwd("/projects/notes").assertSuccess())
        assertEquals(nested, restored.sessionIdForCwd("/projects/notes/nested").assertSuccess())
        restored.removeFolderSessionIds("/projects/notes").assertSuccess()
        val afterDeletion = ProjectStore(app, storage, dispatcher)
        assertNull(afterDeletion.sessionIdForCwd("/projects/notes").assertSuccess())
        assertNull(afterDeletion.sessionIdForCwd("/projects/notes/nested").assertSuccess())
        assertEquals(sibling, afterDeletion.sessionIdForCwd("/projects/notes-other").assertSuccess())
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
            assertEquals(StoredProject(stored.name, stored.folder), ProjectStore(RuntimeEnvironment.getApplication(), fixture.storage, fixture.dispatcher).load().assertSuccess().projects.single())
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
            val beforeDeletion = ProjectStore(RuntimeEnvironment.getApplication(), fixture.storage, fixture.dispatcher)
            assertEquals(calendarSession, beforeDeletion.sessionIdForCwd("/projects/calendar/nested").assertSuccess())
            assertEquals(notesSession, beforeDeletion.sessionIdForCwd("/projects/notes/nested").assertSuccess())
            fixture.deleteCommand(calendar.folder).assertSuccess()
            assertFalse(removed.exists())
            assertTrue(retained.isFile)
            assertEquals(listOf(notes), fixture.projects.state.value.projects.projects)
            val folders = ProjectStore(RuntimeEnvironment.getApplication(), fixture.storage, fixture.dispatcher)
            assertNull(folders.sessionIdForCwd("/projects/calendar/nested").assertSuccess())
            assertEquals(notesSession, folders.sessionIdForCwd("/projects/notes/nested").assertSuccess())
        }
    }

    @Test
    fun aMissingProjectFolderCanStillHaveItsStaleRecordRemoved() = runTest {
        Fixture(testScheduler).use { fixture ->
            runCurrent()
            val project = fixture.projects.create("Notes", "notes").assertSuccess()
            assertTrue(File(fixture.storage.projectsDirectory(), project.folder).delete())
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
            val outside = File(fixture.storage.dataDirectory(), "outside").apply { mkdirs() }
            val marker = File(outside, "preserved.txt").apply { writeText("Keep this file") }
            assertTrue(fixture.deleteCommand(corrupt.folder).assertFailure().message.isNotBlank())
            assertEquals("Keep this file", marker.readText())
            assertEquals(listOf(corrupt), fixture.projects.state.value.projects.projects)
            assertTrue(fixture.cancelledDirectories.isEmpty())
        }
    }

    private class Fixture(
        scheduler: TestCoroutineScheduler,
        private val corruptFolderSessions: Boolean = false,
        private val storedProject: Project? = null,
    ) {
        private val app = RuntimeEnvironment.getApplication()
        val dispatcher = StandardTestDispatcher(scheduler)
        val storage = AgentStorage(app, dispatcher)
        private val store = ProjectStore(app, storage, dispatcher)
        private val device = DeviceTestOwners(dispatcher).deviceControl
        private val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any(), any()) } returns Result.Failure("Offline runtime")
        }
        private val lock = ProjectLock()
        private val registry = ProjectSessionRegistry(host, device, store, dispatcher, lock)
        val projects = ProjectChats(store, lock, registry, dispatcher)
        private val router: DeviceCommandRouter
        private val owner: String
        val cancelledDirectories = mutableListOf<String>()
        var cancelFailure: String? = null

        init {
            val schedules = mockk<ScheduleTasks> {
                coEvery { this@mockk.deleteForDirectory(any()) } coAnswers {
                    val cwd = firstArg<String>()
                    cancelledDirectories.add(cwd)
                    cancelFailure?.let { Result.Failure(it) } ?: Result.Success(Unit)
                }
            }
            owner = device.register(DisplayPolicy.VirtualOnly)
            router = DeviceCommandRouter(mockk(), mockk(), projects, schedules, mockk(), registry, device, mockk())
        }

        suspend fun projectCommand(arguments: JsonObject): Result<JsonElement, DeviceError> {
            val wire = buildJsonObject {
                put("id", "project-command")
                put("owner", owner)
                put("command", "projects")
                put("args", arguments)
            }.toString()
            val decoded = when (val parsed = decodeDeviceRequest(wire)) {
                is Result.Failure -> return Result.Failure(parsed.error.error)
                is Result.Success -> parsed.value
            }
            val result = router.execute(decoded)
            if (result is Result.Failure) return result
            val encoded = appJson.parseToJsonElement(encodeDeviceResponse(decoded.id, result)).jsonObject
            return Result.Success(encoded.getValue("result"))
        }

        suspend fun deleteCommand(folder: String) =
            projectCommand(buildJsonObject { put("operation", "delete"); put("id", folder) })

        suspend fun command(operation: String, vararg arguments: Pair<String, JsonElement>): JsonObject =
            projectCommand(buildJsonObject {
                put("operation", operation)
                arguments.forEach { (key, value) -> put(key, value) }
            }).assertSuccess().jsonObject

        fun marker(project: Project) = File(storage.projectsDirectory(), project.folder).let { dir ->
            File(dir, "preserved.txt").apply { writeText(project.name) }
        }

        suspend fun <T> use(action: suspend (Fixture) -> T): T {
            storage.prepare().assertSuccess()
            if (corruptFolderSessions) File(storage.sessionsDirectory(), "folders.json").writeText("{")
            if (storedProject != null) store.save(StoredProjectsSnapshot(projects = listOf(StoredProject(storedProject.name, storedProject.folder)))).assertSuccess()
            return try { action(this) } finally { close() }
        }

        suspend fun close() { projects.unload().assertSuccess() }
    }
}
