package com.zoffl.mybot.app.gateway

import android.app.Application
import android.content.res.AssetManager
import android.os.Build
import android.system.Os
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = Application::class)
class PiRuntimeInstallerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val environmentId = "a".repeat(64)
    private val abi get() = Build.SUPPORTED_ABIS.first()
    private val assetsByPath = mutableMapOf<String, ByteArray>()

    @Before
    fun setUp() {
        mockkStatic(Os::class)
        every { Os.symlink(any(), any()) } just runs
        every { Os.chmod(any(), any()) } just runs
    }

    @After
    fun tearDown() {
        unmockkStatic(Os::class)
    }

    @Test
    fun installsVerifiedRuntimeSetsPermissionsCreatesDataFoldersAndCleansStaleStage() = runTest {
        val fileBytes = "hello runtime".toByteArray()
        val archive = zip("bin/node" to fileBytes)
        val index = """
            [
              {"kind":"directory","path":"bin","mode":493},
              {"kind":"file","path":"bin/node","mode":493,"size":${fileBytes.size}},
              {"kind":"symlink","path":"bin/latest","mode":511,"target":"node"}
            ]
        """.trimIndent().toByteArray()
        publishManifest(indexBytes = index, archiveBytes = archive, entryCount = 3)
        val staleStage = File(temporary.root, "pi-runtime/.installing/leftover").apply {
            parentFile!!.mkdirs()
            writeText("stale")
        }

        val result = install()

        val expectedRoot = File(temporary.root, "pi-runtime/$environmentId-$abi")
        assertEquals(Result.Success(expectedRoot), result)
        assertEquals("hello runtime", File(expectedRoot, "bin/node").readText())
        assertFalse(staleStage.parentFile!!.exists())
        assertTrue(File(temporary.root, PROJECTS_RELATIVE_PATH).isDirectory)
        assertTrue(File(temporary.root, LINUX_HOME_RELATIVE_PATH).isDirectory)
        verify { Os.chmod(match { it.endsWith("bin") }, 0b111_101_101) }
        verify { Os.chmod(match { it.endsWith("node") }, 0b111_101_101) }
        verify { Os.symlink("node", match { it.endsWith("latest") }) }
    }

    @Test
    fun reusesExistingInstalledRootWithoutReadingIndexOrArchive() = runTest {
        publishManifest(indexBytes = "[]".toByteArray(), archiveBytes = zip(), entryCount = 0)
        assetsByPath.remove("runtime/environment/index.json")
        assetsByPath.remove("runtime/environment/archive.zip")
        val existingRoot = File(temporary.root, "pi-runtime/$environmentId-$abi").apply { mkdirs() }

        val result = install()

        assertEquals(Result.Success(existingRoot), result)
        assertTrue(File(temporary.root, PROJECTS_RELATIVE_PATH).isDirectory)
        assertTrue(File(temporary.root, LINUX_HOME_RELATIVE_PATH).isDirectory)
    }

    @Test
    fun rejectsInvalidManifestAndUnsupportedArchitecture() = runTest {
        publishManifest(indexBytes = "[]".toByteArray(), archiveBytes = zip(), entryCount = 0, schemaVersion = 2)
        assertEquals(Result.Failure("Invalid Pi runtime manifest."), install())

        publishManifest(indexBytes = "[]".toByteArray(), archiveBytes = zip(), entryCount = 0, id = "bad-id")
        assertEquals(Result.Failure("Invalid Pi runtime manifest."), install())

        publishManifest(indexBytes = "[]".toByteArray(), archiveBytes = zip(), entryCount = 0, architecturesJson = "{}")
        assertEquals(Result.Failure("The Pi runtime does not support this device architecture."), install())
    }

    @Test
    fun rejectsDamagedIndexAndEntryCountOrDuplicateMismatches() = runTest {
        val index = """[{"kind":"directory","path":"bin","mode":493}]""".toByteArray()
        publishManifest(indexBytes = index, archiveBytes = zip(), entryCount = 1, indexSha256 = "0".repeat(64))
        assertEquals(Result.Failure("The Pi runtime index is damaged."), install())

        publishManifest(indexBytes = index, archiveBytes = zip(), entryCount = 2)
        assertEquals(Result.Failure("Invalid Pi runtime entries."), install())

        val duplicate = """
            [
              {"kind":"directory","path":"bin","mode":493},
              {"kind":"directory","path":"bin","mode":493}
            ]
        """.trimIndent().toByteArray()
        publishManifest(indexBytes = duplicate, archiveBytes = zip(), entryCount = 2)
        assertEquals(Result.Failure("Invalid Pi runtime entries."), install())
    }

    @Test
    fun rejectsUnsafePathsInvalidParentsAndEscapingLinks() = runTest {
        for (badPath in listOf("a\\b", "/leading", "a//b", ".", "a/../b")) {
            val escaped = badPath.replace("\\", "\\\\")
            val index = """[{"kind":"directory","path":"$escaped","mode":493}]""".toByteArray()
            publishManifest(indexBytes = index, archiveBytes = zip(), entryCount = 1)
            assertEquals(Result.Failure("Unsafe Pi runtime path."), install())
        }

        val missingParent = """[{"kind":"file","path":"bin/node","mode":493,"size":0}]""".toByteArray()
        publishManifest(indexBytes = missingParent, archiveBytes = zip(), entryCount = 1)
        assertEquals(Result.Failure("A Pi runtime entry has an invalid parent directory."), install())

        val fileParent = """
            [
              {"kind":"file","path":"bin","mode":493,"size":0},
              {"kind":"file","path":"bin/node","mode":493,"size":0}
            ]
        """.trimIndent().toByteArray()
        publishManifest(indexBytes = fileParent, archiveBytes = zip(), entryCount = 2)
        assertEquals(Result.Failure("A Pi runtime entry has an invalid parent directory."), install())

        val absoluteTarget = temporary.root.toPath().root.resolve("outside").toString().replace("\\", "\\\\")
        for (badTarget in listOf(absoluteTarget, "../../outside")) {
            val index = """
                [
                  {"kind":"directory","path":"bin","mode":493},
                  {"kind":"symlink","path":"bin/link","mode":511,"target":"$badTarget"}
                ]
            """.trimIndent().toByteArray()
            publishManifest(indexBytes = index, archiveBytes = zip(), entryCount = 2)
            assertEquals(Result.Failure("A Pi runtime link points outside the installation."), install())
        }
    }

    @Test
    fun rejectsArchiveMismatchesAndCleansUpStageDirectory() = runTest {
        val indexOneFile = """
            [
              {"kind":"file","path":"tool","mode":493,"size":4}
            ]
        """.trimIndent().toByteArray()

        publishManifest(indexBytes = indexOneFile, archiveBytes = zip("other" to "abcd".toByteArray()), entryCount = 1)
        assertEquals(Result.Failure("Unexpected Pi runtime file."), install())
        assertFalse(Files.exists(temporary.root.toPath().resolve("pi-runtime/.installing")))

        publishManifest(indexBytes = indexOneFile, archiveBytes = zip("tool" to "ab".toByteArray()), entryCount = 1)
        assertEquals(Result.Failure("Incomplete Pi runtime file."), install())
        assertFalse(Files.exists(temporary.root.toPath().resolve("pi-runtime/.installing")))

        publishManifest(indexBytes = indexOneFile, archiveBytes = zip(), entryCount = 1)
        assertEquals(Result.Failure("The Pi runtime archive is damaged."), install())

        publishManifest(
            indexBytes = indexOneFile,
            archiveBytes = zip("tool" to "abcd".toByteArray()),
            entryCount = 1,
            archiveSha256 = "0".repeat(64),
        )
        assertEquals(Result.Failure("The Pi runtime archive is damaged."), install())
    }

    @Test
    fun returnsFailureWhenManifestAssetIsMissingCorruptOrThrowsWithoutMessage() = runTest {
        assetsByPath.clear()
        assertTrue(install() is Result.Failure)

        assetsByPath["runtime/environment/manifest.json"] = "{not json".toByteArray()
        assertTrue(install() is Result.Failure)

        val fallback = install { throw IOException() }
        assertEquals(Result.Failure("Could not install the Pi runtime."), fallback)
    }

    @Test
    fun retriesAfterTransientFailureAndCachesSuccessfulInstallation() = runTest {
        var openCount = 0
        val dispatcher = UnconfinedTestDispatcher()
        val assets = mockk<AssetManager> {
            every { open(any<String>()) } answers {
                openCount += 1
                if (openCount == 1) throw IOException("temporary read error")
                ByteArrayInputStream(assetsByPath[firstArg()] ?: throw FileNotFoundException(firstArg()))
            }
        }
        val app = mockk<Application> {
            every { filesDir } returns temporary.root
            every { getAssets() } returns assets
        }
        val dispatchers = mockk<AppDispatchers> {
            every { io } returns dispatcher
        }
        publishManifest(indexBytes = "[]".toByteArray(), archiveBytes = zip(), entryCount = 0)
        val installer = PiRuntimeInstaller(app, dispatchers)

        assertEquals(0, openCount)
        assertEquals(Result.Failure("temporary read error"), installer.ensureInstalledRoot())
        val expectedRoot = File(temporary.root, "pi-runtime/$environmentId-$abi")
        assertEquals(Result.Success(expectedRoot), installer.ensureInstalledRoot())
        val readsAfterSuccess = openCount
        assertEquals(Result.Success(expectedRoot), installer.ensureInstalledRoot())
        assertEquals(readsAfterSuccess, openCount)
    }

    private suspend fun install(
        openAsset: (String) -> InputStream = { path ->
            ByteArrayInputStream(assetsByPath[path] ?: throw FileNotFoundException(path))
        },
    ): Result<File, String> {
        val dispatcher = UnconfinedTestDispatcher()
        val assets = mockk<AssetManager> {
            every { open(any<String>()) } answers { openAsset(firstArg()) }
        }
        val app = mockk<Application> {
            every { filesDir } returns temporary.root
            every { getAssets() } returns assets
        }
        val dispatchers = mockk<AppDispatchers> {
            every { io } returns dispatcher
        }
        return PiRuntimeInstaller(app, dispatchers).ensureInstalledRoot()
    }

    private fun publishManifest(
        indexBytes: ByteArray,
        archiveBytes: ByteArray,
        entryCount: Int,
        schemaVersion: Int = 1,
        id: String = environmentId,
        indexSha256: String = sha256(indexBytes),
        archiveSha256: String = sha256(archiveBytes),
        architecturesJson: String? = null,
    ) {
        assetsByPath.clear()
        assetsByPath["runtime/environment/index.json"] = indexBytes
        assetsByPath["runtime/environment/archive.zip"] = archiveBytes
        val architectures = architecturesJson ?: """
            {
              "$abi": {
                "assetPath": "runtime/environment/archive.zip",
                "sha256": "$archiveSha256",
                "indexPath": "runtime/environment/index.json",
                "indexSha256": "$indexSha256",
                "entries": $entryCount
              }
            }
        """.trimIndent()
        val manifest = """
            {
              "schemaVersion": $schemaVersion,
              "environmentId": "$id",
              "architectures": $architectures
            }
        """.trimIndent()
        assetsByPath["runtime/environment/manifest.json"] = manifest.toByteArray()
    }

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, bytes) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
