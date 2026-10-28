package com.zoffl.mybot.runtime

import android.app.Application
import android.os.Build
import android.system.Os
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable


@Serializable
internal data class EnvironmentManifest(
    val schemaVersion: Int,
    val environmentId: String,
    val durableRevision: String,
    val architectures: Map<String, EnvironmentArchitecture>,
)

@Serializable
internal data class EnvironmentArchitecture(
    val assetPath: String,
    val sha256: String,
    val indexPath: String,
    val indexSha256: String,
    val expandedBytes: Long,
    val entries: Int,
)

@Serializable
internal data class EnvironmentEntry(val path: String, val kind: String, val mode: Int, val size: Long = 0, val target: String? = null)

internal class AgentInstaller(private val app: Application, private val storage: AgentStorage) {
    suspend fun prepare(): File = installationLock.withLock { storage.prepare { install() } }

    private fun install(): File {
        val manifest = app.assets.open("runtime/environment/manifest.json").bufferedReader().use {
            appJson.decodeFromString<EnvironmentManifest>(it.readText())
        }
        check(manifest.schemaVersion == 1 && manifest.environmentId.matches(Regex("[a-f0-9]{64}"))) { "Invalid agent environment manifest." }
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in manifest.architectures }
            ?: error("This device architecture is not supported by the agent environment.")
        val architecture = manifest.architectures.getValue(abi)
        val environments = File(app.filesDir, "linux/environments").apply { mkdirs() }
        val root = File(environments, manifest.environmentId + "-" + abi)
        val ready = File(root, ".ready")
        if (ready.isFile && ready.readText() == architecture.sha256) return root
        check(!root.exists()) { "The installed agent environment is incomplete." }
        val stage = File(environments, root.name + ".installing")
        if (stage.exists()) check(stage.deleteRecursively()) { "Could not retry agent installation." }
        check(stage.mkdirs()) { "Could not prepare agent installation." }
        val indexBytes = app.assets.open(architecture.indexPath).use { it.readBytes() }
        check(sha256(indexBytes) == architecture.indexSha256) { "Agent entry index is damaged." }
        val entries = appJson.decodeFromString<List<EnvironmentEntry>>(indexBytes.toString(Charsets.UTF_8))
        check(entries.size == architecture.entries && entries.map { it.path }.toSet().size == entries.size) { "Invalid agent entry index." }
        val paths = entries.associateBy { it.path }
        for ((path) in entries) {
            require(path.isNotEmpty() && !path.startsWith('/') && '\\' !in path && path.split('/').none { it == ".." || it == "." || it.isEmpty() }) { "Unsafe agent entry." }
            var parent = File(path).parent
            while (parent != null) {
                check(paths[parent]?.kind == "directory") { "Agent entry traverses a link." }
                parent = File(parent).parent
            }
        }
        for ((path) in entries.filter { it.kind == "directory" }) File(stage, path).mkdirs()
        val archiveDigest = MessageDigest.getInstance("SHA-256")
        val copied = mutableSetOf<String>()
        app.assets.open(architecture.assetPath).use { input ->
            java.security.DigestInputStream(input, archiveDigest).use { checked ->
                ZipInputStream(checked.buffered()).use { zip ->
                    while (true) {
                        val item = zip.nextEntry ?: break
                        val entry = checkNotNull(paths[item.name]) { "Unknown agent payload." }
                        check(entry.kind == "file" && copied.add(item.name)) { "Unexpected agent payload." }
                        val target = File(stage, entry.path)
                        target.outputStream().use { output -> check(zip.copyTo(output) == entry.size) { "Incomplete agent payload." } }
                        zip.closeEntry()
                    }
                    checked.copyTo(OutputStream.nullOutputStream())
                }
            }
        }
        check(archiveDigest.digest().joinToString("") { "%02x".format(it) } == architecture.sha256) { "Agent archive is damaged." }
        check(copied.size == entries.count { it.kind == "file" }) { "Missing agent payload." }
        for ((path, kind, mode, _, linkTarget) in entries) {
            val target = File(stage, path)
            when (kind) {
                "directory", "file" -> Os.chmod(target.absolutePath, mode and 511)
                "symlink" -> {
                    val link = checkNotNull(linkTarget)
                    check(!link.startsWith('/') && File(target.parentFile, link).canonicalPath.startsWith(stage.canonicalPath + "/")) { "Unsafe agent link." }
                    Os.symlink(link, target.absolutePath)
                }
                else -> error("Unknown agent entry type.")
            }
        }
        check(File(stage, "usr/local/bin/node").isFile && File(stage, "bin/bash").isFile) { "Missing agent executable." }
        File(stage, ".ready").outputStream().use { it.write(architecture.sha256.toByteArray()); it.fd.sync() }
        check(stage.renameTo(root)) { "Could not finish agent installation." }
        return root
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object { val installationLock = Mutex() }
}