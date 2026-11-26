package com.zoffl.mybot.app.gateway

import android.app.Application
import android.os.Build
import android.system.Os
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.getOrElse
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

private const val PERMISSION_BITS = 0x1ff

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
    data class Payload(val path: String, val mode: Int, val size: Long) : RuntimeEntry

    @Serializable
    @SerialName("symlink")
    data class Link(val path: String, val mode: Int, val target: String) : RuntimeEntry
}

private val RuntimeEntry.path: String
    get() = when (this) {
        is RuntimeEntry.Directory -> path
        is RuntimeEntry.Payload -> path
        is RuntimeEntry.Link -> path
    }

private val RuntimeEntry.mode: Int
    get() = when (this) {
        is RuntimeEntry.Directory -> mode
        is RuntimeEntry.Payload -> mode
        is RuntimeEntry.Link -> mode
    }

sealed interface PiRuntimeState {
    data object Installing : PiRuntimeState
    data class Ready(val root: File) : PiRuntimeState
    data class Failed(val error: String) : PiRuntimeState
}

class PiRuntimeInstaller(
    private val app: Application,
    dispatchers: AppDispatchers,
) {
    private val installationScope = CoroutineScope(dispatchers.io)
    private val mutableState = MutableStateFlow<PiRuntimeState>(PiRuntimeState.Installing)
    val state = mutableState.asStateFlow()

    init {
        installationScope.launch {
            mutableState.value = when (val installation = install()) {
                is Result.Success -> PiRuntimeState.Ready(installation.value)
                is Result.Failure -> PiRuntimeState.Failed(installation.error)
            }
        }
    }

    private fun install(): Result<File, String> {
        return captureResult({ it.message ?: "Could not install the Pi runtime." }) {
            val manifest = app.assets.open("runtime/environment/manifest.json").bufferedReader().use {
                appJson.decodeFromString<RuntimeManifest>(it.readText())
            }
            if (manifest.schemaVersion != 1 || !manifest.environmentId.matches(Regex("[a-f0-9]{64}"))) {
                return Result.Failure("Invalid Pi runtime manifest.")
            }
            val abi = Build.SUPPORTED_ABIS.firstOrNull { it in manifest.architectures }
                ?: return Result.Failure("The Pi runtime does not support this device architecture.")
            val archive = manifest.architectures.getValue(abi)
            val base = app.filesDir.toPath().resolve("pi-runtime")
            val root = base.resolve("${manifest.environmentId}-$abi")
            if (Files.isDirectory(root, NOFOLLOW_LINKS)) return Result.Success(root.toFile())

            val entries = readIndex(archive).getOrElse { return Result.Failure(it) }
            val stage = base.resolve(".installing")
            deleteStage(stage)
            Files.createDirectories(stage)
            try {
                extract(archive, entries, stage).getOrElse { return Result.Failure(it) }
                Files.move(stage, root, ATOMIC_MOVE).toFile()
            } finally {
                deleteStage(stage)
            }
        }
    }

    private fun readIndex(archive: RuntimeArchive): Result<List<RuntimeEntry>, String> {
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
            val path = entry.path
            if ('\\' in path || path.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
                return Result.Failure("Unsafe Pi runtime path.")
            }
            val parent = path.substringBeforeLast('/', "")
            if (parent.isNotEmpty() && byPath[parent] !is RuntimeEntry.Directory) {
                return Result.Failure("A Pi runtime entry has an invalid parent directory.")
            }
            if (entry is RuntimeEntry.Link) {
                val target = Path.of(entry.target)
                if (target.isAbsolute || Path.of(path).resolveSibling(target).normalize().startsWith("..")) {
                    return Result.Failure("A Pi runtime link points outside the installation.")
                }
            }
        }
        return Result.Success(entries)
    }

    private fun extract(archive: RuntimeArchive, entries: List<RuntimeEntry>, stage: Path): Result<Unit, String> {
        for ((path) in entries.filterIsInstance<RuntimeEntry.Directory>()) {
            Files.createDirectories(stage.resolve(path))
        }
        val files = entries.filterIsInstance<RuntimeEntry.Payload>()
        extractFiles(archive, files, stage).getOrElse { return Result.Failure(it) }

        for (entry in entries) {
            val path = stage.resolve(entry.path)
            when (entry) {
                is RuntimeEntry.Link -> Os.symlink(entry.target, path.toString())
                is RuntimeEntry.Directory, is RuntimeEntry.Payload -> Os.chmod(path.toString(), entry.mode and PERMISSION_BITS)
            }
        }
        return Result.Success(Unit)
    }

    private fun extractFiles(
        archive: RuntimeArchive,
        files: List<RuntimeEntry.Payload>,
        stage: Path,
    ): Result<Unit, String> {
        val digest = sha256()
        val remaining = files.associateByTo(mutableMapOf()) { it.path }
        DigestInputStream(app.assets.open(archive.assetPath), digest).use { input ->
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val item = zip.nextEntry ?: break
                    val entry = remaining.remove(item.name)
                        ?: return Result.Failure("Unexpected Pi runtime file.")
                    val bytes = Files.newOutputStream(stage.resolve(entry.path)).use { zip.copyTo(it) }
                    if (bytes != entry.size) return Result.Failure("Incomplete Pi runtime file.")
                    zip.closeEntry()
                }
                input.copyTo(OutputStream.nullOutputStream())
            }
        }
        if (remaining.isNotEmpty() || digest.digest().toHexString() != archive.sha256) {
            return Result.Failure("The Pi runtime archive is damaged.")
        }
        return Result.Success(Unit)
    }

    private fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

    private fun deleteStage(stage: Path) {
        if (!Files.exists(stage, NOFOLLOW_LINKS)) return
        Files.walk(stage).use { entries ->
            entries.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }
}
