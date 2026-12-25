package com.zoffl.android.bot.monitor

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.mockk

import android.content.pm.ApplicationInfo

import android.content.Context

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers

import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.gateway.monitor.DiskReading
import com.zoffl.android.bot.gateway.monitor.DiskSnapshot
import com.zoffl.android.bot.gateway.monitor.ProjectDiskSnapshot
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result

class DiskMonitorTest {
    private fun directory() = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "disk-monitor-${UUID.randomUUID()}").apply { mkdirs() }

    private fun allocated(vararg files: File) = files.sumOf { Os.lstat(it.absolutePath).st_blocks * 512L }

    @Test
    fun deniedPathAccessMakesAllDependentUsageUnavailable() = runBlocking {
        val root = File("denied-data")
        mockkObject(root)
        try {
            every { root.absolutePath } throws SecurityException("Path access denied")
            assertEquals(DiskSnapshot(), DeviceSystemMonitor(mockk<Context> { every { dataDir } returns root; every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(root, "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (emptyList<File>()).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk().assertSuccess())
        } finally { unmockkObject(root) }
    }

    @Test
    fun deniedDirectoryListingMakesAllDependentUsageUnavailable() = runBlocking {
        val root = directory()
        mockkObject(root)
        try {
            every { root.listFiles() } throws SecurityException("Directory access denied")
            assertEquals(DiskSnapshot(), DeviceSystemMonitor(mockk<Context> { every { dataDir } returns root; every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(root, "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (emptyList<File>()).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk().assertSuccess())
        } finally {
            unmockkObject(root)
            root.deleteRecursively()
        }
    }

    @Test
    fun separatesBotsPiSandboxAndOtherFilesWithoutCountingPackagePathsTwice() = runBlocking {
        val root = directory()
        val hostMount = File(root, "data/files/linux/environments/current/host")
        try {
            val data = File(root, "data").apply { mkdirs() }
            val sessions = File(data, "files/linux/data/sessions").apply { mkdirs() }
            val projects = File(data, "files/linux/data/projects").apply { mkdirs() }
            val workspace = File(data, "files/linux/data/workspace").apply { mkdirs() }
            val conversation = File(sessions, "conversation.json").apply { writeBytes(ByteArray(8192)) }
            val project = File(projects, "bot.txt").apply { writeBytes(ByteArray(4096)) }
            val work = File(workspace, "result.txt").apply { writeBytes(ByteArray(12288)) }
            val environments = File(data, "files/linux/environments").apply { mkdirs() }
            val environment = File(environments, "current").apply { mkdirs() }
            val runtime = File(environment, "runtime").apply { writeBytes(ByteArray(16384)) }
            hostMount.mkdir()
            Os.chmod(hostMount.absolutePath, 0)
            val opt = File(environment, "opt").apply { mkdirs() }
            val installedPi = File(opt, "pi").apply { mkdirs() }
            val piCode = File(installedPi, "agent.js").apply { writeBytes(ByteArray(8192)) }
            val integration = File(opt, "com.zoffl.android.bot").apply { mkdirs() }
            val host = File(integration, "host.mjs").apply { writeBytes(ByteArray(4096)) }
            val previous = File(environments, "previous").apply { mkdirs() }
            val previousRuntime = File(previous, "node").apply { writeBytes(ByteArray(4096)) }
            val readableHost = File(previous, "host").apply { mkdirs() }
            val hostFile = File(readableHost, "local").apply { writeBytes(ByteArray(4096)) }
            val previousOpt = File(previous, "opt").apply { mkdirs() }
            val previousPi = File(previousOpt, "pi").apply { mkdirs() }
            val previousAgent = File(previousPi, "agent.js").apply { writeBytes(ByteArray(4096)) }
            val pi = File(data, "files/pi").apply { mkdirs() }
            val configuration = File(pi, "settings.json").apply { writeBytes(ByteArray(4096)) }
            val cache = File(data, "cache").apply { mkdirs() }
            val cached = File(cache, "image").apply { writeBytes(ByteArray(4096)) }
            val installation = File(root, "package").apply { mkdirs() }
            val apk = File(installation, "base.apk").apply { writeBytes(ByteArray(20480)) }

            val snapshot = DeviceSystemMonitor(mockk<Context> { every { dataDir } returns data; every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(data, "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (listOf(installation, apk, installation)).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk().assertSuccess()

            assertEquals(DiskReading.Used(allocated(sessions, projects, workspace, conversation, project, work)), snapshot.bots)
            val piBytes = allocated(installedPi, piCode, integration, host, previousPi, previousAgent, pi, configuration)
            val sandboxBytes = allocated(environments, environment, runtime, hostMount, opt,
                previous, previousRuntime, readableHost, hostFile, previousOpt)
            assertEquals(DiskReading.Used(piBytes), snapshot.pi)
            assertEquals(DiskReading.Used(sandboxBytes), snapshot.sandbox)
            assertEquals(allocated(environments, environment, runtime, hostMount, opt, installedPi, piCode, integration,
                host, previous, previousRuntime, readableHost, hostFile, previousOpt, previousPi, previousAgent, pi, configuration), piBytes + sandboxBytes)
            assertEquals(DiskReading.Used(allocated(data, File(data, "files"), File(data, "files/linux"),
                File(data, "files/linux/data"), cache, cached, installation, apk)), snapshot.other)
        } finally {
            if (hostMount.exists()) Os.chmod(hostMount.absolutePath, 448)
            root.deleteRecursively()
        }
    }

    @Test
    fun countsSparseAllocationWithoutFollowingSymlinks() = runBlocking {
        val root = directory()
        try {
            val data = File(root, "data").apply { mkdirs() }
            val workspace = File(data, "files/linux/data/workspace").apply { mkdirs() }
            val sparse = File(workspace, "sparse")
            RandomAccessFile(sparse, "rw").use { it.setLength(64L * 1024 * 1024); it.seek(it.length() - 1); it.write(1) }
            val outside = File(root, "outside").apply { mkdirs() }
            File(outside, "large").writeBytes(ByteArray(128 * 1024))
            val link = File(workspace, "outside-link")
            val cycle = File(workspace, "cycle")
            Os.symlink(outside.absolutePath, link.absolutePath)
            Os.symlink(workspace.absolutePath, cycle.absolutePath)

            val snapshot = DeviceSystemMonitor(mockk<Context> { every { dataDir } returns data; every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(data, "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (emptyList<File>()).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk().assertSuccess()

            assertTrue(allocated(sparse) < sparse.length())
            assertEquals(DiskReading.Used(allocated(workspace, sparse, link, cycle)), snapshot.bots)
            assertEquals(DiskReading.Used(0), snapshot.pi)
            assertEquals(DiskReading.Used(0), snapshot.sandbox)
        } finally {
            File(root, "data/files/linux/data/workspace/cycle").delete()
            File(root, "data/files/linux/data/workspace/outside-link").delete()
            root.deleteRecursively()
        }
    }

    @Test
    fun doesNotFollowAnIntermediateDirectoryLinkAndMissingRootsUseNoDisk() = runBlocking {
        val root = directory()
        try {
            val data = File(root, "data").apply { mkdirs() }
            val files = File(data, "files").apply { mkdirs() }
            val outside = File(root, "outside").apply { mkdirs() }
            val sessions = File(outside, "data/sessions").apply { mkdirs() }
            File(sessions, "conversation").writeBytes(ByteArray(8192))
            val linux = File(files, "linux")
            Os.symlink(outside.absolutePath, linux.absolutePath)

            assertEquals(DiskSnapshot(bots = DiskReading.Used(0), pi = DiskReading.Used(0),
                sandbox = DiskReading.Used(0), other = DiskReading.Used(allocated(data, files, linux))), DeviceSystemMonitor(mockk<Context> { every { dataDir } returns data; every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(data, "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (emptyList<File>()).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk().assertSuccess())
            assertEquals(DiskSnapshot(bots = DiskReading.Used(0), pi = DiskReading.Used(0),
                sandbox = DiskReading.Used(0), other = DiskReading.Used(0)),
                DeviceSystemMonitor(mockk<Context> { every { dataDir } returns File(root, "missing"); every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(File(root, "missing"), "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (emptyList<File>()).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk().assertSuccess())
        } finally {
            File(root, "data/files/linux").delete()
            root.deleteRecursively()
        }
    }

    @Test
    fun environmentLinksDoNotIncludeExternalPiFiles() = runBlocking {
        val root = directory()
        val link = File(root, "data/files/linux/environments/linked")
        try {
            val data = File(root, "data").apply { mkdirs() }
            val environments = File(data, "files/linux/environments").apply { mkdirs() }
            val environment = File(environments, "without-pi").apply { mkdirs() }
            val runtime = File(environment, "node").apply { writeBytes(ByteArray(4096)) }
            val outside = File(root, "outside").apply { mkdirs() }
            val outsidePi = File(outside, "opt/pi").apply { mkdirs() }
            File(outsidePi, "agent.js").writeBytes(ByteArray(16384))
            Os.symlink(outside.absolutePath, link.absolutePath)

            val snapshot = DeviceSystemMonitor(mockk<Context> { every { dataDir } returns data; every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(data, "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (emptyList<File>()).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk().assertSuccess()

            assertEquals(DiskReading.Used(0), snapshot.pi)
            assertEquals(DiskReading.Used(allocated(environments, environment, runtime, link)), snapshot.sandbox)
        } finally {
            link.delete()
            root.deleteRecursively()
        }
    }

    @Test
    fun unreadableEnvironmentAndOptInvalidatePiAndSandbox() = runBlocking {
        val root = directory()
        val environments = File(root, "files/linux/environments").apply { mkdirs() }
        val environment = File(environments, "current").apply { mkdirs() }
        val opt = File(environment, "opt").apply { mkdirs() }
        val pi = File(opt, "pi").apply { mkdirs() }
        val usr = File(environment, "usr").apply { mkdirs() }
        try {
            for (blocked in listOf(environments, environment, opt)) {
                Os.chmod(blocked.absolutePath, 0)
                val snapshot = DeviceSystemMonitor(mockk<Context> { every { dataDir } returns root; every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(root, "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (emptyList<File>()).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk().assertSuccess()
                assertEquals(DiskReading.Unavailable, snapshot.pi)
                assertEquals(DiskReading.Unavailable, snapshot.sandbox)
                Os.chmod(blocked.absolutePath, 448)
            }
            Os.chmod(usr.absolutePath, 0)
            val snapshot = DeviceSystemMonitor(mockk<Context> { every { dataDir } returns root; every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(root, "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (emptyList<File>()).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk().assertSuccess()
            assertEquals(DiskReading.Used(allocated(pi)), snapshot.pi)
            assertEquals(DiskReading.Unavailable, snapshot.sandbox)
        } finally {
            for (file in listOf(environments, environment, opt, usr)) Os.chmod(file.absolutePath, 448)
            root.deleteRecursively()
        }
    }

    @Test
    fun unreadableBotDirectoryIsUnavailableAndScanCanBeCancelled() = runBlocking {
        val root = directory()
        val sessions = File(root, "files/linux/data/sessions").apply { mkdirs() }
        try {
            Os.chmod(sessions.absolutePath, 0)
            assertEquals(DiskReading.Unavailable, DeviceSystemMonitor(mockk<Context> { every { dataDir } returns root; every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(root, "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (emptyList<File>()).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk().assertSuccess().bots)
            Os.chmod(sessions.absolutePath, 448)
            repeat(2000) { File(sessions, it.toString()).writeText("bot") }
            val started = CompletableDeferred<Unit>()
            var cancelled = false
            val scan = launch {
                started.complete(Unit)
                try { fail("Scan completed before cancellation: ${DeviceSystemMonitor(mockk<Context> { every { dataDir } returns root; every { applicationInfo } returns ApplicationInfo().apply {
                sourceDir = File(root, "missing-package").path; nativeLibraryDir = sourceDir; splitSourceDirs = (emptyList<File>()).map { it.path }.toTypedArray()
            } }, mockk(), mockDispatchers(Dispatchers.IO)).disk()}") }
                catch (error: CancellationException) { cancelled = true; throw error }
            }
            started.await()
            scan.cancelAndJoin()
            assertTrue(cancelled)
        } finally {
            Os.chmod(sessions.absolutePath, 448)
            root.deleteRecursively()
        }
    }

    @Test
    fun projectDiskSplitsFolderSessionAndImagesWithSubfolderSessionsAndDeduplication() = runBlocking {
        val root = directory()
        try {
            val data = File(root, "data").apply { mkdirs() }
            val projectDir = File(data, "files/linux/data/projects/alpha").apply { mkdirs() }
            val otherProjectDir = File(data, "files/linux/data/projects/beta").apply { mkdirs() }
            val sessionDir = File(data, "files/linux/data/sessions/session-alpha").apply { mkdirs() }
            val attachmentsDir = File(sessionDir, "attachments").apply { mkdirs() }
            val subSessionDir = File(data, "files/linux/data/sessions/session-sub").apply { mkdirs() }
            val subAttachmentsDir = File(subSessionDir, "attachments").apply { mkdirs() }
            val projectFile = File(projectDir, "notes.txt").apply { writeBytes(ByteArray(8192)) }
            File(otherProjectDir, "other.txt").writeBytes(ByteArray(16384))
            val sessionFile = File(sessionDir, "history.jsonl").apply { writeBytes(ByteArray(4096)) }
            val imageFile = File(attachmentsDir, "photo.png").apply { writeBytes(ByteArray(12288)) }
            val subSessionFile = File(subSessionDir, "sub.jsonl").apply { writeBytes(ByteArray(4096)) }
            val subImageFile = File(subAttachmentsDir, "shot.png").apply { writeBytes(ByteArray(8192)) }

            val store = mockk<ProjectStore> {
                coEvery { sessionIdsForCwd("/projects/alpha") } returns Result.Success(listOf("session-alpha", "session-sub", "session-alpha"))
                coEvery { sessionIdsForCwd("/projects/missing-project") } returns Result.Success(listOf("missing-session"))
            }
            val monitor = DeviceSystemMonitor(mockk<Context> { every { dataDir } returns data }, store, mockDispatchers(Dispatchers.IO))

            assertEquals(
                ProjectDiskSnapshot(
                    folder = DiskReading.Used(allocated(projectDir, projectFile)),
                    session = DiskReading.Used(allocated(sessionDir, sessionFile, subSessionDir, subSessionFile)),
                    images = DiskReading.Used(allocated(attachmentsDir, imageFile, subAttachmentsDir, subImageFile)),
                ),
                monitor.projectDisk("alpha").assertSuccess(),
            )

            coEvery { store.sessionIdsForCwd("/projects/alpha") } returns Result.Success(emptyList())
            assertEquals(
                ProjectDiskSnapshot(
                    folder = DiskReading.Used(allocated(projectDir, projectFile)),
                    session = DiskReading.Used(0L),
                    images = DiskReading.Used(0L),
                ),
                monitor.projectDisk("alpha").assertSuccess(),
            )

            coEvery { store.sessionIdsForCwd("/projects/alpha") } returns Result.Success(listOf("missing-session"))
            assertEquals(
                ProjectDiskSnapshot(
                    folder = DiskReading.Used(allocated(projectDir, projectFile)),
                    session = DiskReading.Used(0L),
                    images = DiskReading.Used(0L),
                ),
                monitor.projectDisk("alpha").assertSuccess(),
            )

            assertEquals(
                ProjectDiskSnapshot(DiskReading.Used(0L), DiskReading.Used(0L), DiskReading.Used(0L)),
                monitor.projectDisk("missing-project").assertSuccess(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun projectDiskRejectsInvalidSegmentsAndDoesNotFollowSymlinks() = runBlocking {
        val root = directory()
        try {
            val data = File(root, "data").apply { mkdirs() }
            val projects = File(data, "files/linux/data/projects").apply { mkdirs() }
            val projectDir = File(projects, "alpha").apply { mkdirs() }
            val sessionDir = File(data, "files/linux/data/sessions/session-alpha").apply { mkdirs() }
            val outside = File(root, "outside").apply { mkdirs() }
            File(outside, "large.bin").writeBytes(ByteArray(65536))
            val innerLink = File(projectDir, "escape")
            val attachmentsLink = File(sessionDir, "attachments")
            Os.symlink(outside.absolutePath, innerLink.absolutePath)
            Os.symlink(outside.absolutePath, attachmentsLink.absolutePath)

            val store = mockk<ProjectStore> {
                coEvery { sessionIdsForCwd(any()) } returns Result.Success(listOf("session-alpha"))
            }
            val monitor = DeviceSystemMonitor(mockk<Context> { every { dataDir } returns data }, store, mockDispatchers(Dispatchers.IO))

            for (bad in listOf("", "   ", ".", "..", "a/b", "a\\b", "bad\u0000name")) {
                monitor.projectDisk(bad).assertFailure()
                coEvery { store.sessionIdsForCwd("/projects/alpha") } returns Result.Success(listOf(bad))
                assertEquals(ProjectDiskSnapshot(), monitor.projectDisk("alpha").assertSuccess())
            }
            coEvery { store.sessionIdsForCwd("/projects/alpha") } returns Result.Success(listOf("session-alpha"))
            assertEquals(
                ProjectDiskSnapshot(
                    folder = DiskReading.Used(allocated(projectDir, innerLink)),
                    session = DiskReading.Used(allocated(sessionDir)),
                    images = DiskReading.Used(allocated(attachmentsLink)),
                ),
                monitor.projectDisk("alpha").assertSuccess(),
            )

            val linkedData = File(root, "linked-data").apply { mkdirs() }
            val linkedFiles = File(linkedData, "files").apply { mkdirs() }
            val linuxLink = File(linkedFiles, "linux")
            Os.symlink(outside.absolutePath, linuxLink.absolutePath)
            val outsideProject = File(outside, "data/projects/alpha").apply { mkdirs() }
            File(outsideProject, "secret.bin").writeBytes(ByteArray(8192))
            val linkedMonitor = DeviceSystemMonitor(mockk<Context> { every { dataDir } returns linkedData }, store, mockDispatchers(Dispatchers.IO))
            assertEquals(
                ProjectDiskSnapshot(DiskReading.Used(0L), DiskReading.Used(0L), DiskReading.Used(0L)),
                linkedMonitor.projectDisk("alpha").assertSuccess(),
            )
        } finally {
            File(root, "data/files/linux/data/projects/alpha/escape").delete()
            File(root, "data/files/linux/data/sessions/session-alpha/attachments").delete()
            File(root, "linked-data/files/linux").delete()
            root.deleteRecursively()
        }
    }

    @Test
    fun projectDiskIsolatesUnreadableSourcesAndPropagatesStoreFailures() = runBlocking {
        val root = directory()
        val projectsDir = File(root, "files/linux/data/projects").apply { mkdirs() }
        val projectDir = File(projectsDir, "alpha").apply { mkdirs() }
        val sessionsDir = File(root, "files/linux/data/sessions").apply { mkdirs() }
        val sessionDir = File(sessionsDir, "session-alpha").apply { mkdirs() }
        val attachmentsDir = File(sessionDir, "attachments").apply { mkdirs() }
        val projectFile = File(projectDir, "notes.txt").apply { writeBytes(ByteArray(4096)) }
        val sessionFile = File(sessionDir, "history.jsonl").apply { writeBytes(ByteArray(4096)) }
        val imageFile = File(attachmentsDir, "pic.png").apply { writeBytes(ByteArray(8192)) }
        try {
            val store = mockk<ProjectStore> {
                coEvery { sessionIdsForCwd("/projects/alpha") } returns Result.Success(listOf("session-alpha"))
            }
            val monitor = DeviceSystemMonitor(mockk<Context> { every { dataDir } returns root }, store, mockDispatchers(Dispatchers.IO))

            Os.chmod(projectDir.absolutePath, 0)
            assertEquals(
                ProjectDiskSnapshot(
                    folder = DiskReading.Unavailable,
                    session = DiskReading.Used(allocated(sessionDir, sessionFile)),
                    images = DiskReading.Used(allocated(attachmentsDir, imageFile)),
                ),
                monitor.projectDisk("alpha").assertSuccess(),
            )
            Os.chmod(projectDir.absolutePath, 448)

            Os.chmod(attachmentsDir.absolutePath, 0)
            assertEquals(
                ProjectDiskSnapshot(
                    folder = DiskReading.Used(allocated(projectDir, projectFile)),
                    session = DiskReading.Used(allocated(sessionDir, sessionFile)),
                    images = DiskReading.Unavailable,
                ),
                monitor.projectDisk("alpha").assertSuccess(),
            )
            Os.chmod(attachmentsDir.absolutePath, 448)

            for (blocked in listOf(sessionDir, sessionsDir)) {
                Os.chmod(blocked.absolutePath, 0)
                assertEquals(
                    ProjectDiskSnapshot(
                        folder = DiskReading.Used(allocated(projectDir, projectFile)),
                        session = DiskReading.Unavailable,
                        images = DiskReading.Unavailable,
                    ),
                    monitor.projectDisk("alpha").assertSuccess(),
                )
                Os.chmod(blocked.absolutePath, 448)
            }

            coEvery { store.sessionIdsForCwd("/projects/alpha") } returns Result.Failure("Corrupt session map.")
            assertEquals(ProjectDiskSnapshot(), monitor.projectDisk("alpha").assertSuccess())
        } finally {
            for (dir in listOf(projectsDir, projectDir, sessionsDir, sessionDir, attachmentsDir)) {
                Os.chmod(dir.absolutePath, 448)
            }
            root.deleteRecursively()
        }
    }
}
