package com.zoffl.mybot

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.SharedPreferences.Editor
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabase.OpenParams
import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.fixtures.releaseAtomicFileMocks
import com.zoffl.mybot.fixtures.replaceAtomicFileWrites
import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.projects.StoredProject
import com.zoffl.mybot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatToolCallDetails
import com.zoffl.mybot.gateway.runtime.DecodedWireEvent
import com.zoffl.mybot.gateway.runtime.HostCommand
import com.zoffl.mybot.gateway.runtime.HostSessionKey
import com.zoffl.mybot.gateway.runtime.PhoneTapLocation
import com.zoffl.mybot.gateway.runtime.PhoneToolAction
import com.zoffl.mybot.gateway.runtime.decodeSessionHostEvent
import com.zoffl.mybot.gateway.runtime.decodeSessionWireEvent
import com.zoffl.mybot.gateway.runtime.hostEventEnvelope
import com.zoffl.mybot.gateway.runtime.parseScreenshotSize
import com.zoffl.mybot.gateway.runtime.parseToolCallDetails
import com.zoffl.mybot.gateway.runtime.toJsonObject
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderHostEvent
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProtocolAndStorageBranchCoverageTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun mockAtomicFileWrites() = replaceAtomicFileWrites()

        @JvmStatic
        @AfterClass
        fun unmockAtomicFileWrites() = releaseAtomicFileMocks()
    }

    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun decodeSessionHostEventRejectsMalformedEnvelopeAndDecodesFatalAndIgnoredEvents() {
        assertTrue(decodeSessionHostEvent("{").assertFailure().isNotBlank())
        assertEquals(
            DecodedWireEvent.Fatal("Host stopped"),
            decodeSessionHostEvent(hostEventEnvelope("""{"type":"fatal","error":"Host stopped"}""")).assertSuccess(),
        )
        assertEquals(
            DecodedWireEvent.Fatal("The agent session stopped."),
            decodeSessionWireEvent("""{"type":"fatal"}""").assertSuccess(),
        )
        assertEquals(
            DecodedWireEvent.Ignored,
            decodeSessionWireEvent("""{"type":"future_event"}""").assertSuccess(),
        )
    }

    @Test
    fun parseToolCallDetailsHandlesBlankMalformedUnknownAndTapCoordinateEdgeCases() {
        assertNull(parseToolCallDetails("read", null))
        assertNull(parseToolCallDetails("read", "   "))
        assertNull(parseToolCallDetails("unknown_tool", """{"path":"/a"}"""))
        assertNull(parseToolCallDetails("read", "{invalid"))
        assertNull(parseToolCallDetails("phone", "{invalid"))
        assertEquals(ChatToolCallDetails.Command("*.kt"), parseToolCallDetails("find", """{"pattern":"*.kt"}"""))
        assertEquals(ChatToolCallDetails.Command("file.kt"), parseToolCallDetails("edit", """{"path":"/dir/file.kt"}"""))

        val phone = parseToolCallDetails(
            "phone",
            """{"actions":[null,{"command":"press"},{"command":"tap","x":10},{"command":"tap","y":20},{"command":"tap","x":12.5,"y":34.25},{"command":"tap","x":1e20,"y":-1e20}]}""",
        ) as ChatToolCallDetails.Phone
        assertTrue(phone.includesScreenshot)
        assertEquals(
            listOf(
                PhoneToolAction.Press(""),
                PhoneToolAction.Tap(null),
                PhoneToolAction.Tap(null),
                PhoneToolAction.Tap(PhoneTapLocation(12.5f, 34.25f, "12.5", "34.25")),
                PhoneToolAction.Tap(PhoneTapLocation(1e20.toFloat(), (-1e20).toFloat(), (1e20).toString(), (-1e20).toString())),
            ),
            phone.actions,
        )
    }

    @Test
    fun parseScreenshotSizeHandlesBlankEmptyNonScreenshotMissingResultAndMissingWidth() {
        assertNull(parseScreenshotSize("   "))
        assertNull(parseScreenshotSize("""{"results":[]}"""))
        assertNull(parseScreenshotSize("""{"results":[{"command":"tap"}]}"""))
        assertNull(parseScreenshotSize("""{"results":[{"command":"screenshot"}]}"""))
        assertNull(parseScreenshotSize("""{"results":[{"command":"screenshot","result":{"height":160}}]}"""))
    }

    @Test
    fun jsonNormalizerHandlesArgumentsOnlyNestedBracketsAndMalformedInputs() {
        assertEquals(
            DecodedWireEvent.Ignored,
            decodeSessionWireEvent("""{"type":"custom","arguments":{"list":[1,2],"text":"a\"b"}}""").assertSuccess(),
        )
        val malformed = listOf(
            "{\"content\":\"unterminated",
            "{\"arguments\":{\"a\":1",
            "{\"arguments\":{\"a\":\"unterminated",
            "}\"content\"",
            " :\"content\" ",
            "[:\"content\"]",
            " ,\"content\" ",
            "\"content\"",
            "[\"content\",\"value\"]",
            "{{\"arguments\":{}}}",
        )
        for (input in malformed) {
            assertTrue(decodeSessionWireEvent(input).assertFailure().isNotBlank())
        }
    }

    @Test
    fun providerHostGatewayRejectsOperationsWhenDisconnectedAndConnectIsIdempotent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = Channel<Result<String, String>>(Channel.UNLIMITED)
        val key = HostSessionKey(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(key)
            every { events(key) } returns events.receiveAsFlow()
            every { closeSession(key) } answers {
                Unit.also { events.close() }
            }
            coEvery { awaitClosed(key) } returns Result.Success(Unit)
        }
        val gateway = ProviderHostGateway(host, mockDispatchers(dispatcher))
        try {
            assertFalse(gateway.isConnected())
            assertEquals("Provider settings stopped.", gateway.getCatalog(ProviderContext()).assertFailure())
            assertEquals("Provider settings stopped.", gateway.answerAuthentication("secret").assertFailure())

            gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly).assertSuccess()
            assertTrue(gateway.isConnected())
            gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly).assertSuccess()
            coVerify(exactly = 1) { host.openSession(any(), any(), any(), any(), any()) }
            assertEquals("No active authentication prompt.", gateway.answerAuthentication("secret").assertFailure())
        } finally {
            events.close()
            gateway.close()
            runCurrent()
        }
    }

    @Test
    fun providerHostGatewayHandlesConcurrentConnectAndIgnoresStaleSessionEvents() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate1 = CompletableDeferred<HostSessionKey>()
        val gate2 = CompletableDeferred<HostSessionKey>()
        val events1 = Channel<Result<String, String>>(Channel.UNLIMITED)
        val events2 = Channel<Result<String, String>>(Channel.UNLIMITED)
        val key1 = HostSessionKey(1L)
        val key2 = HostSessionKey(2L)
        var opens = 0
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                if (++opens == 1) Result.Success(gate1.await()) else Result.Success(gate2.await())
            }
            every { events(key1) } returns events1.receiveAsFlow()
            every { events(key2) } returns events2.receiveAsFlow()
            every { closeSession(key1) } answers {
                Unit.also { events1.close() }
            }
            every { closeSession(key2) } returns Unit
            coEvery { awaitClosed(any()) } returns Result.Success(Unit)
        }
        val gateway = ProviderHostGateway(host, mockDispatchers(dispatcher))
        val received = mutableListOf<ProviderHostEvent>()
        val collector = backgroundScope.launch(dispatcher) { gateway.events.collect(received::add) }
        try {
            val first = async { gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly) }
            val second = async { gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly) }
            runCurrent()

            gate1.complete(key1)
            runCurrent()
            first.await().assertSuccess()

            gate2.complete(key2)
            runCurrent()
            assertEquals("Provider settings already connected.", second.await().assertFailure())
            verify(exactly = 1) { host.closeSession(key2) }
            coVerify(exactly = 1) { host.awaitClosed(key2) }

            events2.trySend(
                Result.Success(
                    hostEventEnvelope("""{"type":"catalog","data":${appJson.encodeToString(ProviderCatalog())}}"""),
                ),
            )
            runCurrent()
            events2.close()
            runCurrent()

            assertTrue(received.isEmpty())
            assertTrue(gateway.isConnected())
        } finally {
            collector.cancel()
            events1.close()
            events2.close()
            gateway.close()
            runCurrent()
        }
    }

    @Test
    fun providerHostGatewayIgnoresImmediateFrameBeforeSessionAssignment() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val key = HostSessionKey(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(key)
            every { events(key) } returns flow {
                emit(Result.Success(hostEventEnvelope("{}")))
                awaitCancellation()
            }
            every { closeSession(key) } returns Unit
            coEvery { awaitClosed(key) } returns Result.Success(Unit)
        }
        val gateway = ProviderHostGateway(host, mockDispatchers(dispatcher))
        try {
            gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly).assertSuccess()
            assertTrue(gateway.isConnected())
        } finally {
            gateway.close()
            runCurrent()
        }
    }

    @Test
    fun providerHostGatewayDecodesAuthPromptOptionsDraftLoginAndMalformedAuthFrames() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = Channel<Result<String, String>>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val key = HostSessionKey(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(key)
            every { events(key) } returns events.receiveAsFlow()
            every { send(key, any()) } answers {
                check(commands.trySend(secondArg<HostCommand<*>>().toJsonObject()).isSuccess)
                Result.Success(Unit)
            }
            every { closeSession(key) } answers {
                Unit.also { events.close() }
            }
            coEvery { awaitClosed(key) } returns Result.Success(Unit)
        }
        val gateway = ProviderHostGateway(host, mockDispatchers(dispatcher))
        val received = mutableListOf<ProviderHostEvent>()
        val collector = backgroundScope.launch(dispatcher) { gateway.events.collect(received::add) }
        try {
            gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly).assertSuccess()
            runCurrent()

            val loginJob = async { gateway.login(ProviderContext(), "openai", "api_key", "draft-1") }
            val command = commands.receive()
            val loginId = command.getValue("id").jsonPrimitive.content
            assertEquals("draft-1", command.getValue("draftId").jsonPrimitive.content)

            val ignoredFrames = listOf(
                """{"type":"response","success":true}""",
                """{"type":"auth_prompt_closed","promptId":"p1"}""",
                """{"type":"auth_prompt"}""",
                """{"type":"auth_prompt","requestId":"$loginId"}""",
                """{"type":"auth_prompt","requestId":"$loginId","prompt":"bad"}""",
                """{"type":"auth_prompt","requestId":"$loginId","prompt":{"type":"select","message":"Choose"}}""",
                """{"type":"auth_prompt","requestId":"$loginId","prompt":{"id":"p1","type":"select"}}""",
                """{"type":"auth_event","event":{"message":"No request"}}""",
            )
            for (frame in ignoredFrames) {
                events.trySend(Result.Success(hostEventEnvelope(frame)))
            }
            runCurrent()
            assertTrue(received.isEmpty())
            assertTrue(gateway.isConnected())

            events.trySend(
                Result.Success(
                    hostEventEnvelope(
                        """{"type":"auth_prompt","requestId":"$loginId","prompt":{"id":"p1","type":"select","message":"Choose","placeholder":"Pick","options":[{"id":"opt1","label":"First"},{"id":"opt2"},{"label":"NoId"}]}}""",
                    ),
                ),
            )
            runCurrent()
            assertEquals(
                listOf(
                    ProviderHostEvent.Auth(
                        ProviderAuthUpdate.Prompt(
                            AuthPrompt("select", "Choose", "Pick", listOf(AuthOption("opt1", "First"))),
                        ),
                    ),
                ),
                received,
            )

            events.trySend(
                Result.Success(
                    hostEventEnvelope("""{"type":"auth_prompt_closed","requestId":"other-request","promptId":"p1"}"""),
                ),
            )
            runCurrent()
            assertEquals(1, received.size)

            events.trySend(
                Result.Success(
                    hostEventEnvelope("""{"type":"response","id":"$loginId","success":true,"data":${appJson.encodeToString(ProviderCatalog())}}"""),
                ),
            )
            assertEquals(ProviderCatalog(), loginJob.await().assertSuccess())
        } finally {
            collector.cancel()
            events.close()
            gateway.close()
            runCurrent()
        }
    }

    @Test
    fun providerHostGatewayDisconnectsOnMissingCatalogDataPromptIdOrProgressEvent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val invalidFrames = listOf(
            """{"type":"catalog"}""",
            """{"type":"auth_prompt_closed","requestId":"req-1"}""",
            """{"type":"auth_event","requestId":"req-1"}""",
        )
        for (frame in invalidFrames) {
            val events = Channel<Result<String, String>>(Channel.UNLIMITED)
            val key = HostSessionKey(1L)
            val host = mockk<AgentHostGateway> {
                coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(key)
                every { events(key) } returns events.receiveAsFlow()
                every { closeSession(key) } answers {
                    Unit.also { events.close() }
                }
                coEvery { awaitClosed(key) } returns Result.Success(Unit)
            }
            val gateway = ProviderHostGateway(host, mockDispatchers(dispatcher))
            val received = mutableListOf<ProviderHostEvent>()
            val collector = backgroundScope.launch(dispatcher) { gateway.events.collect(received::add) }
            try {
                gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly).assertSuccess()
                runCurrent()
                events.trySend(Result.Success(hostEventEnvelope(frame)))
                runCurrent()
                assertFalse(gateway.isConnected())
                assertTrue(ProviderHostEvent.Disconnected("Invalid provider settings event.") in received)
            } finally {
                collector.cancel()
                events.close()
                gateway.close()
                runCurrent()
            }
        }
    }

    @Test
    fun backupArchiveReportsMetadataFailuresInvalidDefaultSessionAndExceptions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val cacheDir = temporary.newFolder()
        val app = mockk<Application> {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } returns cacheDir
        }
        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        val projects = mockk<ProjectStore>()
        val archive = BackupArchive(app, storage, projects, mockDispatchers(dispatcher))

        coEvery { projects.saved() } returns Result.Failure("Saved failed")
        assertEquals("Saved failed", archive.create().assertFailure())

        coEvery { projects.saved() } returns Result.Success(StoredProjectsSnapshot())
        coEvery { projects.savedChatSessionId() } returns Result.Failure("Chat id failed")
        assertEquals("Chat id failed", archive.create().assertFailure())

        coEvery { projects.savedChatSessionId() } returns Result.Success("../bad")
        assertEquals("Invalid conversation ID in backup metadata.", archive.create().assertFailure())

        coEvery { projects.saved() } throws IOException("Disk read error")
        assertEquals("Disk read error", archive.create().assertFailure())

        coEvery { projects.saved() } throws IOException()
        assertEquals("Could not create the backup archive.", archive.create().assertFailure())
    }

    @Test
    fun backupArchiveValidatesSourceRootAndArchiveDestination() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        var cacheDir = temporary.newFolder()
        val app = mockk<Application> {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } answers { cacheDir }
        }
        val projects = mockk<ProjectStore> {
            coEvery { saved() } returns Result.Success(StoredProjectsSnapshot())
            coEvery { savedChatSessionId() } returns Result.Success(null)
        }
        val wrongStorage = mockk<AgentStorage> {
            every { dataDirectory() } returns File(filesDir, "other/data")
        }
        val wrongRootArchive = BackupArchive(app, wrongStorage, projects, mockDispatchers(dispatcher))
        assertEquals("Invalid backup source directory.", wrongRootArchive.create().assertFailure())

        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        val archive = BackupArchive(app, storage, projects, mockDispatchers(dispatcher))
        val dataFile = File(filesDir, "linux/data").apply {
            parentFile?.mkdirs()
            writeText("not a directory")
        }
        assertEquals("Invalid backup source directory.", archive.create().assertFailure())
        assertTrue(dataFile.delete())

        cacheDir = File(temporary.root, "missing-cache-dir")
        assertEquals("Invalid archive destination.", archive.create().assertFailure())

        val cacheFile = temporary.newFile("cache-as-file")
        cacheDir = cacheFile
        assertEquals("Invalid archive destination.", archive.create().assertFailure())
    }

    @Test
    fun backupArchiveRejectsInvalidDatabaseSidecarAndFinalizationFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val cacheDir = temporary.newFolder()
        val app = mockk<Application> {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } returns cacheDir
        }
        val storage = AgentStorage(app, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        val projects = mockk<ProjectStore> {
            coEvery { saved() } returns Result.Success(StoredProjectsSnapshot())
            coEvery { savedChatSessionId() } returns Result.Success(null)
        }
        val archive = BackupArchive(app, storage, projects, mockDispatchers(dispatcher))

        val sub = File(storage.workspaceDirectory(), "sub").apply { mkdirs() }
        val dbFile = File(sub, "test.db").apply { writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)) }
        val walDir = File(sub, "test.db-wal").apply { mkdirs() }
        assertEquals("Invalid database sidecar.", archive.create().assertFailure())

        assertTrue(walDir.delete())
        File(sub, "test.db-wal").writeText("wal-content")
        assertTrue(dbFile.exists())

        mockkStatic(SQLiteDatabase::class)
        try {
            val emptyCursor = mockk<Cursor>(relaxUnitFun = true) {
                every { moveToFirst() } returns false
            }
            val dbWithEmptyCursor = mockk<SQLiteDatabase>(relaxUnitFun = true) {
                every { rawQuery("PRAGMA journal_mode=DELETE", null) } returns emptyCursor
            }
            every { SQLiteDatabase.openDatabase(any<File>(), any<OpenParams>()) } returns dbWithEmptyCursor
            assertEquals("Could not finish the database snapshot.", archive.create().assertFailure())

            val walCursor = mockk<Cursor>(relaxUnitFun = true) {
                every { moveToFirst() } returns true
                every { getString(0) } returns "wal"
            }
            val dbWithWalCursor = mockk<SQLiteDatabase>(relaxUnitFun = true) {
                every { rawQuery("PRAGMA journal_mode=DELETE", null) } returns walCursor
            }
            every { SQLiteDatabase.openDatabase(any<File>(), any<OpenParams>()) } returns dbWithWalCursor
            assertEquals("Could not finish the database snapshot.", archive.create().assertFailure())
        } finally {
            unmockkStatic(SQLiteDatabase::class)
        }
    }

    @Test
    fun backupArchiveDeletesUnpublishedOutputWhenScratchCleanupFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val cacheDir = temporary.newFolder()
        val app = mockk<Application> {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } returns cacheDir
        }
        val storage = AgentStorage(app, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        val projects = mockk<ProjectStore> {
            coEvery { saved() } returns Result.Success(StoredProjectsSnapshot())
            coEvery { savedChatSessionId() } returns Result.Success(null)
        }
        val archive = BackupArchive(app, storage, projects, mockDispatchers(dispatcher))
        File(storage.workspaceDirectory(), "test.db").writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII))

        var scratchDir: File? = null
        mockkStatic(SQLiteDatabase::class)
        try {
            val cursor = mockk<Cursor>(relaxUnitFun = true) {
                every { moveToFirst() } returns true
                every { getString(0) } returns "delete"
            }
            val db = mockk<SQLiteDatabase>(relaxUnitFun = true) {
                every { rawQuery("PRAGMA journal_mode=DELETE", null) } returns cursor
            }
            every { SQLiteDatabase.openDatabase(any<File>(), any<OpenParams>()) } answers {
                val snapshotFile = firstArg<File>()
                scratchDir = snapshotFile.parentFile
                File(snapshotFile.parentFile, "stuck").apply {
                    mkdirs()
                    File(this, "nested.txt").writeText("blocks-delete")
                }
                db
            }

            assertTrue(archive.create().assertFailure().isNotBlank())
            assertFalse(cacheDir.listFiles().orEmpty().any { it.name.endsWith(".zip") })
        } finally {
            unmockkStatic(SQLiteDatabase::class)
            scratchDir?.deleteRecursively()
        }
    }

    @Test
    fun projectStoreCreateValidatesNamesFoldersDuplicatesAndRootCollisions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val context = mockk<Context> { every { this@mockk.filesDir } returns filesDir }
        val storage = AgentStorage(context, mockDispatchers(dispatcher))
        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))

        assertEquals("Enter a project name.", store.create("   ", "valid", emptySet()).assertFailure())
        for (folder in listOf("", ".", "..", "a/b", "a\\b", "a\u0007b")) {
            assertEquals("Enter a single folder name.", store.create("Valid", folder, emptySet()).assertFailure())
        }
        assertEquals(
            "This folder already belongs to a project.",
            store.create("Valid", "taken", setOf("taken")).assertFailure(),
        )

        val blockedRoot = storage.projectsDirectory().apply {
            parentFile?.mkdirs()
            writeText("regular file blocks root directory")
        }
        assertTrue(blockedRoot.isFile)
        assertTrue(store.create("Valid", "alpha", emptySet()).assertFailure().isNotBlank())
    }

    @Test
    fun projectStoreResolvesAndAssignsSessionIdsAcrossWorkspaceProjectsAndFolders() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("linux-projects", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("agent-environment", Context.MODE_PRIVATE).edit().clear().commit()
        val context = spyk(ContextWrapper(app)) {
            every { this@spyk.filesDir } returns filesDir
        }
        val storage = AgentStorage(context, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))

        assertNull(store.sessionIdForCwd("/workspace").assertSuccess())
        val chatId = store.ensureOpenChatSessionId().assertSuccess()
        assertEquals(chatId, store.sessionIdForCwd("/workspace").assertSuccess())

        store.save(
            StoredProjectsSnapshot(
                projects = listOf(
                    StoredProject("First", "first", "first-id"),
                    StoredProject("Second", "second", "   "),
                ),
                selectedFolder = "first",
            ),
        ).assertSuccess()

        assertEquals("first-id", store.sessionIdForCwd("/projects/first").assertSuccess())
        assertNull(store.sessionIdForCwd("/projects/second").assertSuccess())
        assertNull(store.sessionIdForCwd("/projects/missing").assertSuccess())
        assertNull(store.sessionIdForCwd("/projects/").assertSuccess())
        assertNull(store.sessionIdForCwd("/projects/first/nested").assertSuccess())

        assertEquals("first-id", store.ensureSessionIdForCwd("/projects/first").assertSuccess())
        val assigned = store.ensureSessionIdForCwd("/projects/second").assertSuccess()
        assertTrue(assigned.isNotBlank())
        assertEquals(assigned, store.sessionIdForCwd("/projects/second").assertSuccess())
    }

    @Test
    fun projectStoreReportsPreferenceReadWriteAndFolderSessionFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()

        val nullItemsPrefs = mockk<SharedPreferences> {
            every { getString("items", "[]") } returns null
            every { getString("selected-folder", null) } returns null
        }
        val nullItemsContext = mockk<Context> {
            every { this@mockk.filesDir } returns filesDir
            every { getSharedPreferences("linux-projects", Context.MODE_PRIVATE) } returns nullItemsPrefs
        }
        val nullItemsStore = ProjectStore(nullItemsContext, AgentStorage(nullItemsContext, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        assertEquals(StoredProjectsSnapshot(), nullItemsStore.saved().assertSuccess())

        val corruptPrefs = mockk<SharedPreferences> {
            every { getString("items", "[]") } returns "not-json"
        }
        val corruptContext = mockk<Context> {
            every { this@mockk.filesDir } returns filesDir
            every { getSharedPreferences("linux-projects", Context.MODE_PRIVATE) } returns corruptPrefs
        }
        val corruptStore = ProjectStore(corruptContext, AgentStorage(corruptContext, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        assertTrue(corruptStore.ensureSessionIdForCwd("/projects/alpha").assertFailure().isNotBlank())
        assertTrue(corruptStore.sessionIdForCwd("/projects/alpha").assertFailure().isNotBlank())

        val failingEditor = mockk<Editor>()
        every { failingEditor.putString(any(), any()) } returns failingEditor
        every { failingEditor.commit() } returns false
        val failingProjectPrefs = mockk<SharedPreferences> {
            every { getString("items", "[]") } returns """[{"name":"Alpha","folder":"alpha"}]"""
            every { edit() } returns failingEditor
        }
        val failingChatPrefs = mockk<SharedPreferences> {
            every { getString("session-id", null) } returns null
            every { edit() } returns failingEditor
        }
        val commitFailContext = mockk<Context> {
            every { this@mockk.filesDir } returns filesDir
            every { getSharedPreferences("linux-projects", Context.MODE_PRIVATE) } returns failingProjectPrefs
            every { getSharedPreferences("agent-environment", Context.MODE_PRIVATE) } returns failingChatPrefs
        }
        val commitFailStore = ProjectStore(commitFailContext, AgentStorage(commitFailContext, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        assertEquals("Could not save projects.", commitFailStore.ensureSessionIdForCwd("/projects/alpha").assertFailure())
        assertEquals("Could not save the chat identity.", commitFailStore.ensureOpenChatSessionId().assertFailure())

        var chatThrows = 0
        val throwingContext = mockk<Context> {
            every { this@mockk.filesDir } returns filesDir
            every { getSharedPreferences("linux-projects", Context.MODE_PRIVATE) } throws RuntimeException()
            every { getSharedPreferences("agent-environment", Context.MODE_PRIVATE) } answers {
                if (chatThrows++ == 0) throw RuntimeException("chat read failed")
                throw RuntimeException()
            }
        }
        val throwingStore = ProjectStore(throwingContext, AgentStorage(throwingContext, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        assertEquals("Could not read projects.", throwingStore.saved().assertFailure())
        assertEquals("Could not save projects.", throwingStore.save(StoredProjectsSnapshot()).assertFailure())
        assertEquals("chat read failed", throwingStore.ensureOpenChatSessionId().assertFailure())
        assertEquals("Could not read the chat identity.", throwingStore.ensureOpenChatSessionId().assertFailure())

        val folderDir = temporary.newFolder()
        val folderContext = mockk<Context> { every { this@mockk.filesDir } returns folderDir }
        val folderStorage = AgentStorage(folderContext, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        File(folderStorage.sessionsDirectory(), "folders.json").writeText("corrupt")
        val corruptFolderStore = ProjectStore(folderContext, folderStorage, mockDispatchers(dispatcher))
        assertTrue(corruptFolderStore.sessionIdForCwd("/projects/alpha/sub").assertFailure().isNotBlank())
        assertTrue(corruptFolderStore.checkFolderSessionsWithin("/projects/alpha").assertFailure().isNotBlank())

        val saveFailDir = temporary.newFolder()
        val saveFailContext = mockk<Context> { every { this@mockk.filesDir } returns saveFailDir }
        val saveFailStorage = AgentStorage(saveFailContext, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        val saveFailStore = ProjectStore(saveFailContext, saveFailStorage, mockDispatchers(dispatcher))
        saveFailStore.checkFolderSessionsWithin("/workspace").assertSuccess()
        for (name in listOf("folders.json", "folders.json.new", "folders.json.bak")) {
            File(saveFailStorage.sessionsDirectory(), name).apply {
                mkdirs()
                File(this, "blocker").writeText("x")
            }
        }
        assertTrue(saveFailStore.ensureFolderSessionId("/workspace/sub").assertFailure().isNotBlank())
    }

    @Test
    fun projectStoreHandlesDirectoryValidationCanonicalErrorsAndDeletion() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val context = mockk<Context> { every { this@mockk.filesDir } returns filesDir }
        val storage = AgentStorage(context, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))

        File(storage.projectsDirectory(), "blocked").writeText("file")
        assertEquals("Could not create the project folder.", store.ensureProjectDirectory("blocked").assertFailure())

        store.ensureProjectDirectory("ready").assertSuccess()
        store.ensureProjectDirectory("ready").assertSuccess()
        File(File(storage.projectsDirectory(), "ready"), "nested").apply {
            mkdirs()
            File(this, "note.txt").writeText("hello")
        }
        store.deleteDirectory("ready").assertSuccess()
        assertFalse(File(storage.projectsDirectory(), "ready").exists())
        store.deleteDirectory("missing").assertSuccess()
        assertTrue(store.deleteDirectory("../outside").assertFailure().isNotBlank())
        assertTrue(store.checkProjectDirectory("bad\u0000folder").assertFailure().isNotBlank())
    }
}
