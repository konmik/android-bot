package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.util.AppDispatchers
import android.app.Application
import android.os.Build
import android.system.Os
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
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
private val ENVIRONMENT_ID_PATTERN = Regex("[a-f0-9]{64}")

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

    private fun cachedInstalledRoot(): File? {
        val root = installedRoot ?: return null
        return readyRootOrNull(root)
    }

    private fun readyRootOrNull(root: File): File? =
        if (isReadyRoot(root)) root else null

    private fun isReadyRoot(root: File): Boolean {
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return false
        return File(root, ".ready").isFile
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

    private suspend fun install(): Result<File, String> = captureResult(::installError) {
        installChecked()
    }.flatMap { it }

    private fun installError(error: Exception): String = error.message ?: "Could not install the agent environment."

    private suspend fun installChecked(): Result<File, String> {
        val manifestResult = loadValidatedManifest()
        if (manifestResult is Result.Failure) return manifestResult
        val manifest = (manifestResult as Result.Success).value
        val selectedResult = selectArchitecture(manifest)
        if (selectedResult is Result.Failure) return selectedResult
        val (abi, architecture) = (selectedResult as Result.Success).value
        val environments = app.filesDir.toPath().resolve("linux/environments")
        runInterruptible(dispatchers.io) { Files.createDirectories(environments) }
        val rootPath = environments.resolve("${manifest.environmentId}-$abi")
        return installUnderFileLock(environments, rootPath, architecture)
    }

    private suspend fun loadValidatedManifest(): Result<EnvironmentManifest, String> {
        val manifest = runInterruptible(dispatchers.io) {
            BufferedReader(app.assets.open("runtime/environment/manifest.json").reader()).use {
                appJson.decodeFromString<EnvironmentManifest>(it.readText())
            }
        }
        if (manifest.schemaVersion != 1 || !manifest.environmentId.matches(ENVIRONMENT_ID_PATTERN)) {
            return Result.Failure("Invalid agent environment manifest.")
        }
        return Result.Success(manifest)
    }

    private fun selectArchitecture(manifest: EnvironmentManifest): Result<Pair<String, EnvironmentArchitecture>, String> {
        for (abi in Build.SUPPORTED_ABIS) {
            val architecture = manifest.architectures[abi]
            if (architecture != null) return Result.Success(abi to architecture)
        }
        return Result.Failure("This device architecture is not supported by the agent environment.")
    }

    private suspend fun installUnderFileLock(
        environments: Path,
        rootPath: Path,
        architecture: EnvironmentArchitecture,
    ): Result<File, String> {
        val channel = runInterruptible(dispatchers.io) { FileChannel.open(environments.resolve(".install.lock"), CREATE, WRITE) }
        return channel.use { opened ->
            val fileLock = runInterruptible(dispatchers.io) { opened.lock() }
            fileLock.use { ensureRootExtracted(environments, rootPath, architecture) }
        }
    }

    private suspend fun ensureRootExtracted(
        environments: Path,
        rootPath: Path,
        architecture: EnvironmentArchitecture,
    ): Result<File, String> {
        val root = rootPath.toFile()
        if (isAlreadyInstalled(root, architecture.sha256)) return Result.Success(root)
        if (Files.exists(rootPath, NOFOLLOW_LINKS)) {
            return Result.Failure("The installed agent environment is incomplete.")
        }
        val extracted = extractToRoot(environments, rootPath, architecture)
        return if (extracted is Result.Failure) extracted else Result.Success(root)
    }

    private fun isAlreadyInstalled(root: File, expectedSha: String): Boolean {
        val ready = File(root, ".ready")
        return ready.isFile && ready.readText() == expectedSha
    }

    private suspend fun extractToRoot(environments: Path, root: Path, architecture: EnvironmentArchitecture): Result<Unit, String> {
        val stage = environments.resolve("${root.fileName}.installing")
        prepareStageDirectory(stage)
        var finished = false
        try {
            val result = populateAndPromoteStage(stage, root, architecture)
            finished = result is Result.Success
            return result
        } finally {
            cleanupIncompleteStage(finished, stage)
        }
    }

    private suspend fun prepareStageDirectory(stage: Path) {
        runInterruptible(dispatchers.io) {
            deleteDirectory(stage)
            Files.createDirectories(stage)
        }
    }

    private suspend fun populateAndPromoteStage(
        stage: Path,
        root: Path,
        architecture: EnvironmentArchitecture,
    ): Result<Unit, String> {
        val entriesResult = loadVerifiedIndex(architecture)
        if (entriesResult is Result.Failure) return entriesResult
        return extractAndPromoteStage(stage, root, architecture, (entriesResult as Result.Success).value)
    }

    private suspend fun extractAndPromoteStage(
        stage: Path,
        root: Path,
        architecture: EnvironmentArchitecture,
        entries: List<EnvironmentEntry>,
    ): Result<Unit, String> {
        val extracted = extract(architecture, entries, stage)
        if (extracted is Result.Failure) return extracted
        return finalizeStage(stage, root, architecture)
    }

    private suspend fun finalizeStage(
        stage: Path,
        root: Path,
        architecture: EnvironmentArchitecture,
    ): Result<Unit, String> {
        val stageDir = stage.toFile()
        if (!hasRequiredExecutables(stageDir)) return Result.Failure("Missing agent executable.")
        promoteStage(stage, stageDir, root, architecture.sha256)
        return Result.Success(Unit)
    }

    private fun hasRequiredExecutables(stageDir: File): Boolean {
        if (!File(stageDir, "usr/local/bin/node").isFile) return false
        return File(stageDir, "bin/bash").isFile
    }

    private suspend fun promoteStage(stage: Path, stageDir: File, root: Path, sha256: String) {
        runInterruptible(dispatchers.io) {
            File(stageDir, ".ready").outputStream().use { it.write(sha256.toByteArray()); it.fd.sync() }
            Files.move(stage, root, ATOMIC_MOVE)
        }
    }

    private fun cleanupIncompleteStage(finished: Boolean, stage: Path) {
        if (!finished) deleteDirectorySafely(stage)
    }

    private fun loadVerifiedIndex(architecture: EnvironmentArchitecture): Result<List<EnvironmentEntry>, String> {
        val entriesResult = readIndexEntries(architecture)
        if (entriesResult is Result.Failure) return entriesResult
        val entries = (entriesResult as Result.Success).value
        val valid = validateEntryTree(entries, architecture)
        return if (valid is Result.Failure) valid else Result.Success(entries)
    }

    private fun readIndexEntries(architecture: EnvironmentArchitecture): Result<List<EnvironmentEntry>, String> {
        val indexBytes = app.assets.open(architecture.indexPath).use { it.readBytes() }
        if (sha256(indexBytes) != architecture.indexSha256) return Result.Failure("Agent entry index is damaged.")
        return Result.Success(appJson.decodeFromString(indexBytes.toString(Charsets.UTF_8)))
    }

    private fun validateEntryTree(entries: List<EnvironmentEntry>, architecture: EnvironmentArchitecture): Result<Unit, String> {
        val paths = entries.associateBy { it.path }
        if (entries.size != architecture.entries || paths.size != entries.size) {
            return Result.Failure("Invalid agent entry index.")
        }
        return validateAllEntryPaths(entries, paths)
    }

    private fun validateAllEntryPaths(
        entries: List<EnvironmentEntry>,
        paths: Map<String, EnvironmentEntry>,
    ): Result<Unit, String> {
        for (entry in entries) {
            val error = validateEntryPath(entry, paths)
            if (error != null) return Result.Failure(error)
        }
        return Result.Success(Unit)
    }

    private fun validateEntryPath(entry: EnvironmentEntry, paths: Map<String, EnvironmentEntry>): String? {
        if (isUnsafePath(entry.path)) return "Unsafe agent entry."
        if (traversesNonDirectory(entry.path, paths)) return "Agent entry traverses a link."
        return null
    }

    private fun traversesNonDirectory(path: String, paths: Map<String, EnvironmentEntry>): Boolean {
        var parent = path.substringBeforeLast('/', "")
        while (parent.isNotEmpty()) {
            if (paths[parent]?.kind != "directory") return true
            parent = parent.substringBeforeLast('/', "")
        }
        return false
    }

    private suspend fun extract(architecture: EnvironmentArchitecture, entries: List<EnvironmentEntry>, stage: Path): Result<Unit, String> {
        createStageDirectories(entries, stage)
        val unpacked = unpackVerifiedArchive(architecture, entries.associateBy { it.path }, stage)
        if (unpacked is Result.Failure) return unpacked
        if ((unpacked as Result.Success).value.size != countFileEntries(entries)) return Result.Failure("Missing agent payload.")
        return applyStageMetadata(entries, stage)
    }

    private fun createStageDirectories(entries: List<EnvironmentEntry>, stage: Path) {
        for (entry in entries) {
            if (entry.kind == "directory") Files.createDirectories(stage.resolve(entry.path))
        }
    }

    private suspend fun unpackVerifiedArchive(
        architecture: EnvironmentArchitecture,
        paths: Map<String, EnvironmentEntry>,
        stage: Path,
    ): Result<Set<String>, String> {
        val archiveDigest = MessageDigest.getInstance("SHA-256")
        val copied = mutableSetOf<String>()
        val unpacked = streamArchiveEntries(architecture.assetPath, archiveDigest, paths, stage, copied)
        if (unpacked is Result.Failure) return unpacked
        if (archiveDigest.digest().toHexString() != architecture.sha256) return Result.Failure("Agent archive is damaged.")
        return Result.Success(copied)
    }

    private suspend fun streamArchiveEntries(
        assetPath: String,
        archiveDigest: MessageDigest,
        paths: Map<String, EnvironmentEntry>,
        stage: Path,
        copied: MutableSet<String>,
    ): Result<Unit, String> = app.assets.open(assetPath).use { input ->
        DigestInputStream(input, archiveDigest).use { checked ->
            ZipInputStream(checked.buffered()).use { zip ->
                val result = unpackZipEntries(zip, paths, stage, copied)
                if (result is Result.Failure) return result
                checked.copyTo(OutputStream.nullOutputStream())
                Result.Success(Unit)
            }
        }
    }

    private suspend fun unpackZipEntries(
        zip: ZipInputStream,
        paths: Map<String, EnvironmentEntry>,
        stage: Path,
        copied: MutableSet<String>,
    ): Result<Unit, String> {
        val context = currentCoroutineContext()
        while (true) {
            context.ensureActive()
            val item = zip.nextEntry ?: return Result.Success(Unit)
            val result = extractZipItem(zip, item.name, paths, stage, copied)
            if (result is Result.Failure) return result
        }
    }

    private fun extractZipItem(
        zip: ZipInputStream,
        name: String,
        paths: Map<String, EnvironmentEntry>,
        stage: Path,
        copied: MutableSet<String>,
    ): Result<Unit, String> {
        val entry = paths[name] ?: return Result.Failure("Unknown agent payload.")
        if (entry.kind != "file" || !copied.add(name)) return Result.Failure("Unexpected agent payload.")
        val written = copyZipPayload(zip, stage.resolve(entry.path), entry.size)
        if (written is Result.Failure) return written
        zip.closeEntry()
        return Result.Success(Unit)
    }

    private fun copyZipPayload(zip: ZipInputStream, target: Path, expectedSize: Long): Result<Unit, String> {
        val bytes = Files.newOutputStream(target).use { output -> zip.copyTo(output) }
        return if (bytes == expectedSize) Result.Success(Unit) else Result.Failure("Incomplete agent payload.")
    }

    private fun countFileEntries(entries: List<EnvironmentEntry>): Int {
        var total = 0
        for (entry in entries) {
            if (entry.kind == "file") total++
        }
        return total
    }

    private suspend fun applyStageMetadata(entries: List<EnvironmentEntry>, stage: Path): Result<Unit, String> {
        val context = currentCoroutineContext()
        for (entry in entries) {
            context.ensureActive()
            val result = applyEntryMetadata(entry, stage)
            if (result is Result.Failure) return result
        }
        return Result.Success(Unit)
    }

    private fun applyEntryMetadata(entry: EnvironmentEntry, stage: Path): Result<Unit, String> {
        val target = stage.resolve(entry.path)
        if (entry.kind == "directory" || entry.kind == "file") {
            Os.chmod(target.toString(), entry.mode and PERMISSION_BITS)
            return Result.Success(Unit)
        }
        if (entry.kind == "symlink") return createSafeSymlink(entry, target)
        return Result.Failure("Unknown agent entry type.")
    }

    private fun createSafeSymlink(entry: EnvironmentEntry, target: Path): Result<Unit, String> {
        val link = entry.target ?: return Result.Failure("Unsafe agent link.")
        if (linkEscapesInstallation(entry.path, link)) return Result.Failure("Unsafe agent link.")
        Os.symlink(link, target.toString())
        return Result.Success(Unit)
    }

    private fun isUnsafePath(path: String): Boolean =
        '\\' in path || path.split('/').any { it in UNSAFE_PATH_SEGMENTS }

    private fun linkEscapesInstallation(path: String, target: String): Boolean {
        if (isEmptyOrRootTarget(target)) return true
        return resolvedLinkEscapes(path, Path.of(target))
    }

    private fun isEmptyOrRootTarget(target: String): Boolean {
        if (target.isEmpty()) return true
        return target.startsWith('/')
    }

    private fun resolvedLinkEscapes(path: String, resolved: Path): Boolean {
        if (resolved.isAbsolute) return true
        return normalizedLinkEscapes(Path.of(path).resolveSibling(resolved).normalize())
    }

    private fun normalizedLinkEscapes(normalized: Path): Boolean {
        if (normalized.startsWith("..")) return true
        return normalized.toString().isEmpty()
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
