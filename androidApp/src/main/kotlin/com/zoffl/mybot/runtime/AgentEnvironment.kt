package com.zoffl.mybot.runtime

import android.annotation.SuppressLint
import android.app.Application
import android.os.Build
import android.system.Os
import android.system.OsConstants
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.settings.ProviderSettings
import com.zoffl.mybot.device.DeviceControl
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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

@Serializable
private data class ModelConfiguration(val apiKey: String? = null)

internal fun interface AgentRuntimeFactory {
    operator fun invoke(child: Process): AgentRuntime
}

internal class AgentEnvironment(
    private val app: Application,
    val storage: Storage,
    private val providerSettings: ProviderSettings,
    private val createRuntime: AgentRuntimeFactory,
) {
    class Storage(private val files: File) {
        val root = File(files, "linux/data")
        val sessions = File(root, "sessions")
        val projects = File(root, "projects")
        val workspace = File(root, "workspace")
        val home = File(root, "home")
        val temporary = File(root, "tmp")

        fun <T> prepare(action: () -> T): T = synchronized(storageLock) {
            val linux = File(files, "linux").apply { mkdirs() }
            RandomAccessFile(File(linux, "installation.lock"), "rw").channel.use { channel ->
                channel.lock().use {
                    migrate()
                    action()
                }
            }
        }

        private fun migrate() {
            val legacy = File(files, "linux/rootfs")
            check(root.isDirectory || root.mkdirs()) { "Could not create agent storage." }
            val marker = File(root, ".migrated")
            if (!marker.exists()) {
                for ((name, target) in listOf("sessions" to sessions, "projects" to projects, "workspace" to workspace)) {
                    val source = File(legacy, name)
                    if (source.exists()) {
                        check(!target.exists()) { "Both previous and current $name data exist. Agent storage needs repair." }
                        check(source.renameTo(target)) { "Could not migrate $name data." }
                    }
                }
                marker.writeText("1")
            }
            for (directory in listOf(sessions, projects, workspace, home, temporary)) {
                check(directory.isDirectory || directory.mkdirs()) { "Could not create agent storage." }
            }
        }

        private companion object {
            val storageLock = Any()
        }
    }

    fun hasClosingSessions(): Boolean = AgentRuntime.hasClosingSessions()

    @SuppressLint("UseKtx")
    fun defaultSessionId(): String = synchronized(identityLock) {
        val preferences = app.getSharedPreferences("agent-environment", 0)
        preferences.getString("session-id", null)?.let { return@synchronized it }
        val old = File(app.noBackupFilesDir, "embedded-linux.json")
        val id = if (old.exists()) {
            val value = appJson.parseToJsonElement(old.readText())
            value.jsonObject.getValue("sessionId").jsonPrimitive.content.also {
                require(UUID.fromString(it).toString() == it) { "Invalid previous Linux session ID." }
            }
        } else UUID.randomUUID().toString()
        check(preferences.edit().putString("session-id", id).commit()) { "Could not save the chat identity." }
        id
    }

    @SuppressLint("UseKtx")
    fun newDefaultSessionId(): String = synchronized(identityLock) {
        val id = UUID.randomUUID().toString()
        check(app.getSharedPreferences("agent-environment", 0).edit().putString("session-id", id).commit()) {
            "Could not save the chat identity."
        }
        id
    }

    suspend fun open(directory: File?, sessionId: String, deviceOwner: String, linuxDirectory: String? = null): AgentConnection = withContext(Dispatchers.IO) {
        val workspace = linuxDirectory ?: if (directory == null) "/workspace" else "/projects/${directory.name}"
        require(UUID.fromString(sessionId).toString() == sessionId) { "Invalid conversation ID." }
        runtimeLock.withLock {
            AgentRuntime.awaitAvailable(sessionId)
            val runtime = runtime()
            try {
                val working = if (directory == null) storage.workspace else File(storage.projects, directory.name)
                check(working.isDirectory || working.mkdirs()) { "Could not create the workspace." }
                val session = File(storage.sessions, sessionId)
                check(session.isDirectory || session.mkdirs()) { "Could not create the session." }
                runtime.open(sessionId, workspace, deviceOwner, DeviceControl.displayPolicy(deviceOwner))
            } catch (error: Exception) {
                runtime.closeIfUnused()
                throw error
            }
        }
    }

    suspend fun openSettings(sessionId: String, deviceOwner: String, cwd: String = "/workspace"): AgentConnection = withContext(Dispatchers.IO) {
        runtimeLock.withLock {
            val runtime = runtime()
            try {
                runtime.open(sessionId, cwd, deviceOwner, DeviceControl.displayPolicy(deviceOwner), settings = true)
            } catch (error: Exception) { runtime.closeIfUnused(); throw error }
        }
    }

    suspend fun retain(): AutoCloseable = withContext(Dispatchers.IO) {
        runtimeLock.withLock { runtime().retain() }
    }

    private suspend fun runtime(): AgentRuntime = sharedRuntime?.takeIf { it.isAccepting() }
        ?: createRuntime(launch(null, UUID.randomUUID().toString(), "", null, listOf(
            "/usr/local/bin/node", "--import", "/opt/pi/packages/coding-agent/src/experimental/source-resolver.ts", "/opt/mybot/host.mjs",
        ))).also { sharedRuntime = it }

    suspend fun openShell(cwd: String, command: String, owner: String): Process = withContext(Dispatchers.IO) {
        launch(null, UUID.randomUUID().toString(), owner, cwd, listOf("/bin/bash", "-c", "read -r token && exec /bin/bash -lc \"$1\"", "mybot-schedule", command))
    }

    private suspend fun launch(directory: File?, sessionId: String, deviceOwner: String, linuxDirectory: String?, command: List<String>): Process = withContext(Dispatchers.IO) {
        require(UUID.fromString(sessionId).toString() == sessionId) { "Invalid conversation ID." }
        val root = installationLock.withLock {
            storage.prepare { install() }
        }
        val workspace = linuxDirectory ?: if (directory == null) "/workspace" else "/projects/${directory.name}"
        val working = if (directory == null) storage.workspace else File(storage.projects, directory.name)
        check(working.isDirectory || working.mkdirs()) { "Could not create the workspace." }
        val session = File(storage.sessions, sessionId).apply { mkdirs() }
        val credentials = File(app.filesDir, "pi/agent").apply { mkdirs() }
        providerSettings.initialize()
        val native = app.applicationInfo.nativeLibraryDir
        val key = app.assets.open("runtime/model.json").bufferedReader().use {
            appJson.decodeFromString<ModelConfiguration>(it.readText()).apiKey
        }
        val bindings = listOf("/dev", "/proc", "/sys") + listOf(
            storage.sessions.absolutePath + ":/sessions",
            storage.projects.absolutePath + ":/projects",
            storage.workspace.absolutePath + ":/workspace",
            storage.home.absolutePath + ":/root",
            storage.temporary.absolutePath + ":/tmp",
            credentials.absolutePath + ":/credentials",
            DeviceControl.start(app).absolutePath + ":/device-control",
        )
        val builder = ProcessBuilder(listOf("/system/bin/setsid", "$native/libproot_exec.so", "--link2symlink", "-0", "-r", root.absolutePath) +
            bindings.flatMap { listOf("-b", it) } + listOf(
                "-w", workspace, "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/bin:/usr/bin:/bin",
                "TMPDIR=/tmp", "SHELL=/bin/bash", "LANG=C.UTF-8", "PI_DURABLE_SOURCE=/opt/pi",
                "PI_CODING_AGENT_DIR=/sessions/${session.name}",
                "PHONE_OWNER=$deviceOwner", "PHONE_SOCKET=/device-control/control.sock",
            ) + listOfNotNull(key?.takeIf { it.isNotBlank() }?.let { "DEEPSEEK_API_KEY=$it" }) + command).directory(app.filesDir)
        builder.environment().clear()
        builder.environment().putAll(mapOf(
            "LD_LIBRARY_PATH" to native, "PROOT_LOADER" to "$native/libproot_loader.so",
            "PROOT_LOADER_32" to "$native/libproot_loader32.so", "PROOT_TMP_DIR" to app.cacheDir.absolutePath,
        ))
        val child = try { builder.start() } catch (error: Exception) {
            DeviceControl.unregister(deviceOwner)
            throw error
        }
        child
    }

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

    private companion object {
        val installationLock = Mutex()
        val runtimeLock = Mutex()
        var sharedRuntime: AgentRuntime? = null
        val identityLock = Any()
    }
}

internal fun stopAgentProcess(child: Process) {
    if (child.isAlive) {
        val pid = Regex("pid=(\\d+)").find(child.toString())?.groupValues?.get(1)?.toInt()
        if (pid != null) runCatching {
            val group = File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[2].toInt()
            if (group == pid) Os.kill(-group, OsConstants.SIGKILL)
        }
        if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly()
    }
    child.destroy()
}
