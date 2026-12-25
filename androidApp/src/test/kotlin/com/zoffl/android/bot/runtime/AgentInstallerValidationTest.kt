package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.content.Context

import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import android.app.Application
import android.content.res.AssetManager
import android.os.Build
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.appJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.EnvironmentArchitecture
import com.zoffl.android.bot.gateway.runtime.EnvironmentEntry
import com.zoffl.android.bot.gateway.runtime.EnvironmentManifest

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = Application::class)
class AgentInstallerValidationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val assetsByPath = mutableMapOf<String, ByteArray>()
    private val assets = mockk<AssetManager> {
        every { open(any<String>()) } answers { ByteArrayInputStream(assetsByPath[firstArg()] ?: throw FileNotFoundException(firstArg())) }
    }
    private val app = spyk(RuntimeEnvironment.getApplication()) {
        every { getAssets() } returns this@AgentInstallerValidationTest.assets
    }
    private val environmentId = "a".repeat(64)
    private val abi get() = Build.SUPPORTED_ABIS.first()

    @Before
    fun isolateInstallationFiles() { every { app.filesDir } returns temporary.root }

    @Test
    fun invalidManifestAndUnsupportedArchitecturesDoNotCreateAnEnvironment() = runTest {
        for (manifest in listOf(
            manifest().copy(schemaVersion = 2),
            manifest().copy(environmentId = "not-a-digest"),
            manifest().copy(environmentId = "A".repeat(64)),
            manifest().copy(architectures = emptyMap()),
        )) {
            assetsByPath["runtime/environment/manifest.json"] = appJson.encodeToString(manifest).toByteArray()
            val error = installer().prepare().assertFailure()
            assertEquals(if (manifest.architectures.isEmpty()) "This device architecture is not supported by the agent environment."
                else "Invalid agent environment manifest.", error)
            assertFalse(File(app.filesDir, "linux/environments").exists())
        }
    }

    @Test
    fun aReadyEnvironmentIsReusedWithoutReadingItsPayload() = runTest {
        publish(emptyList())
        val root = File(app.filesDir, "linux/environments/$environmentId-$abi").apply { mkdirs() }
        File(root, ".ready").writeText(sha256(assetsByPath.getValue("payload.zip")))
        addTimezone(root)
        val personal = File(root, "keep.txt").apply { writeText("existing installation") }
        assetsByPath.remove("payload.zip")
        assetsByPath.remove("index.json")
        assertEquals(root, installer().prepare().assertSuccess())
        assertEquals("existing installation", personal.readText())
        assertFalse(File(root.parentFile, root.name + ".installing").exists())
    }

    @Test
    fun cachedRootReusesVerifiedInstallationWithoutReopeningManifest() = runTest {
        publish(emptyList())
        val root = File(app.filesDir, "linux/environments/$environmentId-$abi").apply { mkdirs() }
        File(root, ".ready").writeText(sha256(assetsByPath.getValue("payload.zip")))
        addTimezone(root)
        val cachedInstaller = installer()

        assertEquals(root, cachedInstaller.prepare().assertSuccess())
        assetsByPath.remove("runtime/environment/manifest.json")
        assertEquals(root, cachedInstaller.prepare().assertSuccess())
    }

    @Test
    fun incompleteInstallationsArePreservedInsteadOfBeingOverwritten() = runTest {
        publish(emptyList())
        val root = File(app.filesDir, "linux/environments/$environmentId-$abi").apply { mkdirs() }
        val ready = File(root, ".ready").apply { writeText("different archive") }
        val existing = File(root, "keep.txt").apply { writeText("recoverable data") }
        assertEquals("The installed agent environment is incomplete.", installer().prepare().assertFailure())
        assertEquals("different archive", ready.readText())
        assertEquals("recoverable data", existing.readText())
        ready.writeText(sha256(assetsByPath.getValue("payload.zip")))
        addTimezone(root)
        assertEquals(root, installer().prepare().assertSuccess())
    }

    @Test
    fun aDamagedIndexIsRejectedAndItsAbandonedStageCanBeRetried() = runTest {
        publish(emptyList())
        assetsByPath["index.json"] = "damaged".toByteArray()
        assertEquals("Agent entry index is damaged.", installer().prepare().assertFailure())
        val stage = File(app.filesDir, "linux/environments/$environmentId-$abi.installing").apply { mkdirs() }
        val abandoned = File(stage, "abandoned.txt").apply { writeText("partial install") }
        publish(listOf(EnvironmentEntry("future", "unsupported", 0)))
        assertEquals("Unknown agent entry type.", installer().prepare().assertFailure())
        assertFalse(abandoned.exists())
        assertFalse(File(stage.parentFile, "$environmentId-$abi/.ready").exists())
    }

    @Test
    fun duplicateEntriesAndAnIncorrectEntryCountAreRejected() = runTest {
        val entry = EnvironmentEntry("payload", "file", 420, 1)
        for ((entries, count) in listOf(listOf(entry, entry) to 2, listOf(entry) to 2)) {
            publish(entries, declaredCount = count)
            assertEquals("Invalid agent entry index.", installer().prepare().assertFailure())
        }
    }

    @Test
    fun unsafePathsAndParentsCannotEscapeTheInstallationStage() = runTest {
        for (path in listOf("", "/outside", "back\\slash", ".", "..", "a/../outside", "a/./file", "a//file", "a/")) {
            publish(listOf(EnvironmentEntry(path, "file", 420)))
            assertEquals(path, "Unsafe agent entry.", installer().prepare().assertFailure())
        }
        for (entries in listOf(
            listOf(EnvironmentEntry("missing/file", "file", 420)),
            listOf(EnvironmentEntry("parent", "symlink", 511, target = "elsewhere"), EnvironmentEntry("parent/file", "file", 420)),
        )) {
            publish(entries)
            assertEquals("Agent entry traverses a link.", installer().prepare().assertFailure())
        }
        assertFalse(File(app.filesDir, "linux/environments/outside").exists())
    }

    @Test
    fun archivesMustContainOnlyDeclaredFilesWithTheirExactSize() = runTest {
        val payload = "payload" to "one".toByteArray()
        for ((entries, expected) in listOf(
            emptyList<EnvironmentEntry>() to "Unknown agent payload.",
            listOf(EnvironmentEntry("payload", "directory", 493)) to "Unexpected agent payload.",
            listOf(EnvironmentEntry("payload", "file", 420, 4)) to "Incomplete agent payload.",
        )) {
            publish(entries, listOf(payload))
            assertEquals(expected, installer().prepare().assertFailure())
        }
    }

    @Test
    fun theArchiveDigestAndAllDeclaredFilesAreRequired() = runTest {
        val entry = EnvironmentEntry("payload", "file", 420, 3)
        publish(listOf(entry), listOf("payload" to "one".toByteArray()), archiveSha = "0".repeat(64))
        assertEquals("Agent archive is damaged.", installer().prepare().assertFailure())
        publish(listOf(entry))
        assertEquals("Missing agent payload.", installer().prepare().assertFailure())
    }

    @Test
    fun linksMustHaveRelativeTargetsInsideTheInstallationStage() = runTest {
        for (target in listOf(null, "/outside", "../outside", ".")) {
            publish(listOf(EnvironmentEntry("link", "symlink", 511, target = target)))
            assertEquals("Unsafe agent link.", installer().prepare().assertFailure())
        }
    }

    @Test
    fun anArchiveWithoutTheRequiredExecutablesCannotBecomeReady() = runTest {
        for ((entries, files) in listOf(
            emptyList<EnvironmentEntry>() to emptyList(),
            listOf(EnvironmentEntry("payload", "file", 420, 3)) to listOf("payload" to "one".toByteArray()),
        )) {
            publish(entries, files)
            assertEquals("Missing agent executable.", installer().prepare().assertFailure())
            assertFalse(File(app.filesDir, "linux/environments/$environmentId-$abi/.ready").exists())
        }
    }

    private fun installer() = AgentInstaller(app, AgentStorage(app, mockDispatchers(Dispatchers.Unconfined)), mockDispatchers(Dispatchers.Unconfined))

    private fun addTimezone(root: File) {
        File(root, "etc").mkdirs()
        File(root, "usr/share/zoneinfo/${TimeZone.getDefault().id}").apply { parentFile!!.mkdirs(); writeText("timezone data") }
    }

    private fun manifest(architecture: EnvironmentArchitecture = EnvironmentArchitecture("payload.zip", "", "index.json", "", 0, 0)) =
        EnvironmentManifest(1, environmentId, "revision", mapOf(abi to architecture))

    private fun publish(
        entries: List<EnvironmentEntry>,
        files: List<Pair<String, ByteArray>> = emptyList(),
        declaredCount: Int = entries.size,
        archiveSha: String? = null,
    ) {
        val index = appJson.encodeToString(entries).toByteArray()
        val archive = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                for ((name, contents) in files) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(contents)
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        val architecture = EnvironmentArchitecture("payload.zip", archiveSha ?: sha256(archive), "index.json", sha256(index), files.sumOf { it.second.size.toLong() }, declaredCount)
        assetsByPath["runtime/environment/manifest.json"] = appJson.encodeToString(manifest(architecture)).toByteArray()
        assetsByPath[architecture.indexPath] = index
        assetsByPath[architecture.assetPath] = archive
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

}
