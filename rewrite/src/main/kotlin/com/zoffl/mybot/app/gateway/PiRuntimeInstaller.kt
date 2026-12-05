package com.zoffl.mybot.app.gateway

import android.app.Application
import android.os.Build
import android.system.Os
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.getOrElse
import java.io.File
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

const val PROJECTS_RELATIVE_PATH = "linux/data/projects"
const val LINUX_HOME_RELATIVE_PATH = "linux/data/home"
const val PROOT_PROJECTS_PATH = "/projects"

private const val PERMISSION_BITS = 0x1ff
private val UNSAFE_PATH_SEGMENTS = setOf("", ".", "..")

@Serializable
private data class RuntimeManifest(
    val schemaVersion: Int,
    val environmentId: String,
    val architectures: Map<String, RuntimeArchive>,
)

@Serializable
private data class RuntimeArchive(
    val assetPath: String,
    val sha256: String,
    val indexPath: String,
    val indexSha256: String,
    val entries: Int,
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
@JsonClassDiscriminator("kind")
private sealed interface RuntimeEntry {
    @Serializable
    @SerialName("directory")
    data class Directory(val path: String, val mode: Int) : RuntimeEntry

    @Serializable
    @SerialName("file")
    data class RegularFile(val path: String, val mode: Int, val size: Long) : RuntimeEntry

    @Serializable
    @SerialName("symlink")
    data class Link(val path: String, val mode: Int, val target: String) : RuntimeEntry
}

private val RuntimeEntry.path: String
    get() = when (this) {
        is RuntimeEntry.Directory -> path
        is RuntimeEntry.RegularFile -> path
        is RuntimeEntry.Link -> path
    }

private val RuntimeEntry.mode: Int
    get() = when (this) {
        is RuntimeEntry.Directory -> mode
        is RuntimeEntry.RegularFile -> mode
        is RuntimeEntry.Link -> mode
    }

class PiRuntimeInstaller(
    private val app: Application,
    private val dispatchers: AppDispatchers,
) {
    private val installMutex = Mutex()
    private val installedRoot = MutableStateFlow<File?>(null)

    suspend fun ensureInstalledRoot(): Result<File, String> {
        installedRoot.value?.let { return Result.Success(it) }
        return installMutex.withLock {
            installedRoot.value?.let { return@withLock Result.Success(it) }
            val result = captureResult({ it.message ?: "Could not install the Pi runtime." }) {
                runInterruptible(dispatchers.io) { ensureInstalled() }
            }.flatMap { it }
            if (result is Result.Success) {
                installedRoot.update { result.value }
            }
            result
        }
    }

    private fun ensureInstalled(): Result<File, String> {
        val manifest = loadManifest().getOrElse { return Result.Failure(it) }
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in manifest.architectures }
            ?: return Result.Failure("The Pi runtime does not support this device architecture.")
        val archive = manifest.architectures.getValue(abi)
        val base = app.filesDir.toPath().resolve("pi-runtime")
        val root = base.resolve("${manifest.environmentId}-$abi")
        installIfNeeded(base, root, archive).getOrElse { return Result.Failure(it) }
        Files.createDirectories(app.filesDir.toPath().resolve(PROJECTS_RELATIVE_PATH))
        Files.createDirectories(app.filesDir.toPath().resolve(LINUX_HOME_RELATIVE_PATH))
        return Result.Success(root.toFile())
    }

    private fun installIfNeeded(base: Path, root: Path, archive: RuntimeArchive): Result<Unit, String> {
        Files.createDirectories(base)
        return FileChannel.open(base.resolve(".install.lock"), CREATE, WRITE).use { channel ->
            channel.lock().use {
                if (Files.isDirectory(root, NOFOLLOW_LINKS)) Result.Success(Unit)
                else extractToRoot(base, root, archive)
            }
        }
    }

    private fun extractToRoot(base: Path, root: Path, archive: RuntimeArchive): Result<Unit, String> {
        val entries = loadVerifiedIndex(archive).getOrElse { return Result.Failure(it) }
        val stage = base.resolve(".installing")
        deleteStage(stage)
        Files.createDirectories(stage)
        try {
            extract(archive, entries, stage).getOrElse { return Result.Failure(it) }
            Files.move(stage, root, ATOMIC_MOVE)
        } finally {
            deleteStageSafely(stage)
        }
        return Result.Success(Unit)
    }

    private fun loadManifest(): Result<RuntimeManifest, String> {
        val manifest = app.assets.open("runtime/environment/manifest.json").bufferedReader().use {
            appJson.decodeFromString<RuntimeManifest>(it.readText())
        }
        if (manifest.schemaVersion != 1 || !manifest.environmentId.matches(Regex("[a-f0-9]{64}"))) {
            return Result.Failure("Invalid Pi runtime manifest.")
        }
        return Result.Success(manifest)
    }

    private fun loadVerifiedIndex(archive: RuntimeArchive): Result<List<RuntimeEntry>, String> {
        val index = app.assets.open(archive.indexPath).use { it.readBytes() }
        if (sha256().digest(index).toHexString() != archive.indexSha256) {
            return Result.Failure("The Pi runtime index is damaged.")
        }
        val entries = appJson.decodeFromString<List<RuntimeEntry>>(index.toString(Charsets.UTF_8))
        val byPath = entries.associateBy { it.path }
        if (entries.size != archive.entries || byPath.size != entries.size) {
            return Result.Failure("Invalid Pi runtime entries.")
        }
        for (entry in entries) {
            validateEntry(entry, byPath)?.let { return Result.Failure(it) }
        }
        return Result.Success(entries)
    }

    private fun validateEntry(entry: RuntimeEntry, byPath: Map<String, RuntimeEntry>): String? = when {
        isUnsafePath(entry.path) -> "Unsafe Pi runtime path."
        hasInvalidParent(entry.path, byPath) -> "A Pi runtime entry has an invalid parent directory."
        entry is RuntimeEntry.Link && linkEscapesInstallation(entry.path, entry.target) ->
            "A Pi runtime link points outside the installation."
        else -> null
    }

    private fun isUnsafePath(path: String): Boolean =
        '\\' in path || path.split('/').any { it in UNSAFE_PATH_SEGMENTS }

    private fun hasInvalidParent(path: String, byPath: Map<String, RuntimeEntry>): Boolean {
        val parent = path.substringBeforeLast('/', "")
        return parent.isNotEmpty() && byPath[parent] !is RuntimeEntry.Directory
    }

    private fun linkEscapesInstallation(path: String, target: String): Boolean {
        val resolved = Path.of(target)
        return resolved.isAbsolute || Path.of(path).resolveSibling(resolved).normalize().startsWith("..")
    }

    private fun extract(archive: RuntimeArchive, entries: List<RuntimeEntry>, stage: Path): Result<Unit, String> {
        for ((path) in entries.filterIsInstance<RuntimeEntry.Directory>()) {
            Files.createDirectories(stage.resolve(path))
        }
        val files = entries.filterIsInstance<RuntimeEntry.RegularFile>()
        extractAndVerifyFiles(archive, files, stage).getOrElse { return Result.Failure(it) }

        for (entry in entries) {
            val path = stage.resolve(entry.path)
            when (entry) {
                is RuntimeEntry.Link -> Os.symlink(entry.target, path.toString())
                is RuntimeEntry.Directory, is RuntimeEntry.RegularFile -> Os.chmod(path.toString(), entry.mode and PERMISSION_BITS)
            }
        }
        return Result.Success(Unit)
    }

    private fun extractAndVerifyFiles(
        archive: RuntimeArchive,
        files: List<RuntimeEntry.RegularFile>,
        stage: Path,
    ): Result<Unit, String> {
        val digest = sha256()
        val remaining = files.associateByTo(mutableMapOf()) { it.path }
        DigestInputStream(app.assets.open(archive.assetPath), digest).use { input ->
            ZipInputStream(input.buffered()).use { zip ->
                extractZipEntries(zip, remaining, stage).getOrElse { return Result.Failure(it) }
                input.copyTo(OutputStream.nullOutputStream())
            }
        }
        if (remaining.isNotEmpty() || digest.digest().toHexString() != archive.sha256) {
            return Result.Failure("The Pi runtime archive is damaged.")
        }
        return Result.Success(Unit)
    }

    private fun extractZipEntries(
        zip: ZipInputStream,
        remaining: MutableMap<String, RuntimeEntry.RegularFile>,
        stage: Path,
    ): Result<Unit, String> {
        while (true) {
            val item = zip.nextEntry ?: return Result.Success(Unit)
            val entry = remaining.remove(item.name) ?: return Result.Failure("Unexpected Pi runtime file.")
            val bytes = Files.newOutputStream(stage.resolve(entry.path)).use { zip.copyTo(it) }
            if (bytes != entry.size) return Result.Failure("Incomplete Pi runtime file.")
            zip.closeEntry()
        }
    }

    private fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

    private fun deleteStageSafely(stage: Path) {
        captureResult("Could not remove staging directory.") {
            deleteStage(stage)
        }
    }

    private fun deleteStage(stage: Path) {
        if (!Files.exists(stage, NOFOLLOW_LINKS)) return
        Files.walk(stage).use { entries ->
            entries.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }
}
