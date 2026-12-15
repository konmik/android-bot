package com.zoffl.mybot.gateway.runtime

import java.io.BufferedReader
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import android.app.Application
import android.os.Build
import android.system.Os
import com.zoffl.mybot.util.appJson
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.security.DigestInputStream
import java.util.TimeZone
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING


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
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun prepare(): Result<File, String> = withContext(ioDispatcher) {
        installationLock.withLock {
            storage.prepare().getOrElse { return@withLock Result.Failure(it) }
            val root = install().getOrElse { return@withLock Result.Failure(it) }
            synchronizeTimezone(root, TimeZone.getDefault().id).getOrElse { return@withLock Result.Failure(it) }
            Result.Success(root)
        }
    }

    suspend fun refreshTimezones(): Result<Unit, String> = withContext(ioDispatcher) {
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

    private suspend fun install(): Result<File, String> {
        return captureResult({ it.message ?: "Could not install the agent environment." }) {
        val manifest = BufferedReader(app.assets.open("runtime/environment/manifest.json").reader()).use {
            appJson.decodeFromString<EnvironmentManifest>(it.readText())
        }
        if (!(manifest.schemaVersion == 1 && manifest.environmentId.matches(Regex("[a-f0-9]{64}")))) return Result.Failure("Invalid agent environment manifest.")
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in manifest.architectures }
            ?: return Result.Failure("This device architecture is not supported by the agent environment.")
        val architecture = manifest.architectures.getValue(abi)
        val environments = File(app.filesDir, "linux/environments").apply { mkdirs() }
        val root = File(environments, manifest.environmentId + "-" + abi)
        val ready = File(root, ".ready")
        if (ready.isFile && ready.readText() == architecture.sha256) return Result.Success(root)
        if (root.exists()) return Result.Failure("The installed agent environment is incomplete.")
        val stage = File(environments, root.name + ".installing")
        if (stage.exists()) if (!(stage.deleteRecursively())) return Result.Failure("Could not retry agent installation.")
        if (!(stage.mkdirs())) return Result.Failure("Could not prepare agent installation.")
        var finished = false
        try {
            val indexBytes = app.assets.open(architecture.indexPath).use { it.readBytes() }
            if (!(sha256(indexBytes) == architecture.indexSha256)) return Result.Failure("Agent entry index is damaged.")
            val entries = appJson.decodeFromString<List<EnvironmentEntry>>(indexBytes.toString(Charsets.UTF_8))
            if (!(entries.size == architecture.entries && entries.map { it.path }.toSet().size == entries.size)) return Result.Failure("Invalid agent entry index.")
            val paths = entries.associateBy { it.path }
            for ((path) in entries) {
                if (!(path.isNotEmpty() && !path.startsWith('/') && '\\' !in path && path.split('/').none { it == ".." || it == "." || it.isEmpty() })) return Result.Failure("Unsafe agent entry.")
                var parent = File(path).parent
                while (parent != null) {
                    if (!(paths[parent]?.kind == "directory")) return Result.Failure("Agent entry traverses a link.")
                    parent = File(parent).parent
                }
            }
            for ((path) in entries.filter { it.kind == "directory" }) File(stage, path).mkdirs()
            val archiveDigest = MessageDigest.getInstance("SHA-256")
            val copied = mutableSetOf<String>()
            app.assets.open(architecture.assetPath).use { input ->
                DigestInputStream(input, archiveDigest).use { checked ->
                    ZipInputStream(checked.buffered()).use { zip ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val item = zip.nextEntry ?: break
                            val entry = (paths[item.name] ?: return Result.Failure("Unknown agent payload."))
                            if (!(entry.kind == "file" && copied.add(item.name))) return Result.Failure("Unexpected agent payload.")
                            val target = File(stage, entry.path)
                            target.outputStream().use { output -> if (!(zip.copyTo(output) == entry.size)) return Result.Failure("Incomplete agent payload.") }
                            zip.closeEntry()
                        }
                        checked.copyTo(OutputStream.nullOutputStream())
                    }
                }
            }
            if (!(archiveDigest.digest().joinToString("") { "%02x".format(it) } == architecture.sha256)) return Result.Failure("Agent archive is damaged.")
            if (!(copied.size == entries.count { it.kind == "file" })) return Result.Failure("Missing agent payload.")
            for ((path, kind, mode, _, linkTarget) in entries) {
                currentCoroutineContext().ensureActive()
                val target = File(stage, path)
                when (kind) {
                    "directory", "file" -> Os.chmod(target.absolutePath, mode and 511)
                    "symlink" -> {
                        val link = linkTarget ?: return Result.Failure("Unsafe agent link.")
                        if (!(!link.startsWith('/') && File(target.parentFile, link).canonicalPath.startsWith(stage.canonicalPath + "/"))) return Result.Failure("Unsafe agent link.")
                        Os.symlink(link, target.absolutePath)
                    }
                    else -> return Result.Failure("Unknown agent entry type.")
                }
            }
            if (!(File(stage, "usr/local/bin/node").isFile && File(stage, "bin/bash").isFile)) return Result.Failure("Missing agent executable.")
            File(stage, ".ready").outputStream().use { it.write(architecture.sha256.toByteArray()); it.fd.sync() }
            if (!(stage.renameTo(root))) return Result.Failure("Could not finish agent installation.")
            finished = true
            root
        } finally {
            if (!finished) captureResult({}) { stage.deleteRecursively() }
        }
        }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val installationLock = Mutex()
}
