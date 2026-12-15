package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.util.AppDispatchers
import android.app.Application
import android.os.Build
import android.system.Os
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import java.io.BufferedReader
import java.io.File
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.TimeZone
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

private const val PERMISSION_BITS = 0x1ff
private val UNSAFE_PATH_SEGMENTS = setOf("", ".", "..")

@Serializable
data class EnvironmentManifest(
    val schemaVersion: Int,
    val environmentId: String,
    val durableRevision: String,
    val architectures: Map<String, EnvironmentArchitecture>,
)

@Serializable
data class EnvironmentArchitecture(
    val assetPath: String,
    val sha256: String,
    val indexPath: String,
    val indexSha256: String,
    val expandedBytes: Long,
    val entries: Int,
)

@Serializable
data class EnvironmentEntry(val path: String, val kind: String, val mode: Int, val size: Long = 0, val target: String? = null)

class AgentInstaller(
    private val app: Application,
    private val storage: AgentStorage,
    private val dispatchers: AppDispatchers,
) {
    private val installationLock = Mutex()
    private var installedRoot: File? = null

    suspend fun prepare(): Result<File, String> = withContext(dispatchers.io) {
        installationLock.withLock {
            storage.prepare().getOrElse { return@withLock Result.Failure(it) }
            val root = cachedInstalledRoot() ?: install().getOrElse { return@withLock Result.Failure(it) }
            installedRoot = root
            synchronizeTimezone(root, TimeZone.getDefault().id).getOrElse { return@withLock Result.Failure(it) }
            Result.Success(root)
        }
    }

    suspend fun refreshTimezones(): Result<Unit, String> = withContext(dispatchers.io) {
        installationLock.withLock {
            storage.prepare().getOrElse { return@withLock Result.Failure(it) }
            val timezone = TimeZone.getDefault().id
            val roots = File(app.filesDir, "linux/environments").listFiles().orEmpty()
            for (root in roots.filter { it.isDirectory && File(it, ".ready").isFile }) {
                synchronizeTimezone(root, timezone).getOrElse { return@withLock Result.Failure(it) }
            }
            Result.Success(Unit)
        }
    }

    private fun cachedInstalledRoot(): File? = installedRoot?.takeIf { root ->
        Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) && File(root, ".ready").isFile
    }

    private fun synchronizeTimezone(root: File, timezone: String): Result<Unit, String> =
        captureResult({ it.message ?: "Could not update the agent timezone." }) {
            val zones = File(root, "usr/share/zoneinfo").canonicalFile
            val source = File(zones, timezone).canonicalFile
            if (!source.path.startsWith(zones.path + File.separator) || !source.isFile) {
                return Result.Failure("The agent environment does not contain timezone $timezone.")
            }
            val etc = File(root, "etc")
            replaceTimezoneFile(File(etc, "localtime"), source.readBytes())
            replaceTimezoneFile(File(etc, "timezone"), "$timezone\n".toByteArray())
        }

    private fun replaceTimezoneFile(target: File, contents: ByteArray) {
        val temporary = File.createTempFile("timezone-", ".tmp", target.parentFile)
        try {
            temporary.outputStream().use { it.write(contents); it.fd.sync() }
            Files.move(temporary.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    private suspend fun install(): Result<File, String> = captureResult({ it.message ?: "Could not install the agent environment." }) {
        val manifest = runInterruptible(dispatchers.io) {
            BufferedReader(app.assets.open("runtime/environment/manifest.json").reader()).use {
                appJson.decodeFromString<EnvironmentManifest>(it.readText())
            }
        }
        if (manifest.schemaVersion != 1 || !manifest.environmentId.matches(Regex("[a-f0-9]{64}"))) {
            return Result.Failure("Invalid agent environment manifest.")
        }
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in manifest.architectures }
            ?: return Result.Failure("This device architecture is not supported by the agent environment.")
        val architecture = manifest.architectures.getValue(abi)
        val environments = app.filesDir.toPath().resolve("linux/environments")
        runInterruptible(dispatchers.io) { Files.createDirectories(environments) }
        val rootPath = environments.resolve("${manifest.environmentId}-$abi")
        val root = rootPath.toFile()
        val channel = runInterruptible(dispatchers.io) { FileChannel.open(environments.resolve(".install.lock"), CREATE, WRITE) }
        channel.use { opened ->
            val fileLock = runInterruptible(dispatchers.io) { opened.lock() }
            fileLock.use {
                val ready = File(root, ".ready")
                if (ready.isFile && ready.readText() == architecture.sha256) return Result.Success(root)
                if (Files.exists(rootPath, NOFOLLOW_LINKS)) {
                    return Result.Failure("The installed agent environment is incomplete.")
                }
                extractToRoot(environments, rootPath, architecture).getOrElse { return Result.Failure(it) }
                Result.Success(root)
            }
        }
    }.flatMap { it }

    private suspend fun extractToRoot(environments: Path, root: Path, architecture: EnvironmentArchitecture): Result<Unit, String> {
        val stage = environments.resolve("${root.fileName}.installing")
        runInterruptible(dispatchers.io) {
            deleteDirectory(stage)
            Files.createDirectories(stage)
        }
        var finished = false
        try {
            val entries = loadVerifiedIndex(architecture).getOrElse { return Result.Failure(it) }
            extract(architecture, entries, stage).getOrElse { return Result.Failure(it) }
            val stageDir = stage.toFile()
            if (!(File(stageDir, "usr/local/bin/node").isFile && File(stageDir, "bin/bash").isFile)) {
                return Result.Failure("Missing agent executable.")
            }
            runInterruptible(dispatchers.io) {
                File(stageDir, ".ready").outputStream().use { it.write(architecture.sha256.toByteArray()); it.fd.sync() }
                Files.move(stage, root, ATOMIC_MOVE)
            }
            finished = true
            return Result.Success(Unit)
        } finally {
            if (!finished) deleteDirectorySafely(stage)
        }
    }

    private fun loadVerifiedIndex(architecture: EnvironmentArchitecture): Result<List<EnvironmentEntry>, String> {
        val indexBytes = app.assets.open(architecture.indexPath).use { it.readBytes() }
        if (sha256(indexBytes) != architecture.indexSha256) return Result.Failure("Agent entry index is damaged.")
        val entries = appJson.decodeFromString<List<EnvironmentEntry>>(indexBytes.toString(Charsets.UTF_8))
        val paths = entries.associateBy { it.path }
        if (entries.size != architecture.entries || paths.size != entries.size) {
            return Result.Failure("Invalid agent entry index.")
        }
        for (entry in entries) {
            if (isUnsafePath(entry.path)) return Result.Failure("Unsafe agent entry.")
            var parent = entry.path.substringBeforeLast('/', "")
            while (parent.isNotEmpty()) {
                if (paths[parent]?.kind != "directory") return Result.Failure("Agent entry traverses a link.")
                parent = parent.substringBeforeLast('/', "")
            }
        }
        return Result.Success(entries)
    }

    private suspend fun extract(architecture: EnvironmentArchitecture, entries: List<EnvironmentEntry>, stage: Path): Result<Unit, String> {
        val paths = entries.associateBy { it.path }
        for (entry in entries) {
            if (entry.kind == "directory") Files.createDirectories(stage.resolve(entry.path))
        }
        val archiveDigest = MessageDigest.getInstance("SHA-256")
        val copied = mutableSetOf<String>()
        app.assets.open(architecture.assetPath).use { input ->
            DigestInputStream(input, archiveDigest).use { checked ->
                ZipInputStream(checked.buffered()).use { zip ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val item = zip.nextEntry ?: break
                        val entry = paths[item.name] ?: return Result.Failure("Unknown agent payload.")
                        if (entry.kind != "file" || !copied.add(item.name)) return Result.Failure("Unexpected agent payload.")
                        val target = stage.resolve(entry.path)
                        val bytes = Files.newOutputStream(target).use { output -> zip.copyTo(output) }
                        if (bytes != entry.size) return Result.Failure("Incomplete agent payload.")
                        zip.closeEntry()
                    }
                    checked.copyTo(OutputStream.nullOutputStream())
                }
            }
        }
        if (archiveDigest.digest().toHexString() != architecture.sha256) return Result.Failure("Agent archive is damaged.")
        if (copied.size != entries.count { it.kind == "file" }) return Result.Failure("Missing agent payload.")
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val target = stage.resolve(entry.path)
            when (entry.kind) {
                "directory", "file" -> Os.chmod(target.toString(), entry.mode and PERMISSION_BITS)
                "symlink" -> {
                    val link = entry.target ?: return Result.Failure("Unsafe agent link.")
                    if (linkEscapesInstallation(entry.path, link)) return Result.Failure("Unsafe agent link.")
                    Os.symlink(link, target.toString())
                }
                else -> return Result.Failure("Unknown agent entry type.")
            }
        }
        return Result.Success(Unit)
    }

    private fun isUnsafePath(path: String): Boolean =
        '\\' in path || path.split('/').any { it in UNSAFE_PATH_SEGMENTS }

    private fun linkEscapesInstallation(path: String, target: String): Boolean {
        if (target.isEmpty() || target.startsWith('/')) return true
        val resolved = Path.of(target)
        if (resolved.isAbsolute) return true
        val normalized = Path.of(path).resolveSibling(resolved).normalize()
        return normalized.startsWith("..") || normalized.toString().isEmpty()
    }

    private fun deleteDirectorySafely(directory: Path) {
        captureResult({}) { deleteDirectory(directory) }
    }

    private fun deleteDirectory(directory: Path) {
        if (!Files.exists(directory, NOFOLLOW_LINKS)) return
        Files.walk(directory).use { entries ->
            entries.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
}
