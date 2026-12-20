package com.zoffl.mybot.gateway.monitor

import com.zoffl.mybot.util.AppDispatchers
import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.HOST_MOUNT_DIRECTORY
import com.zoffl.mybot.stateful.projects.projectCwd
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

class DeviceSystemMonitor(
    private val context: Context,
    private val projectStore: ProjectStore,
    private val dispatchers: AppDispatchers,
) {
    private enum class DiskCategory { Bots, Pi, Sandbox, Other }

    fun observeRam(waitFirst: Boolean = false): Flow<Result<MonitorSnapshot, String>> = flow {
        if (waitFirst) delay(2.seconds)
        while (currentCoroutineContext().isActive) {
            val snapshot = ram()
            currentCoroutineContext().ensureActive()
            emit(snapshot)
            delay(2.seconds)
        }
    }

    suspend fun ram(): Result<MonitorSnapshot, String> = withContext(dispatchers.io) {
        captureResult("Could not read memory usage.") {
            readRam(File("/proc"), Process.myPid(), Process.myUid())
        }
    }

    private suspend fun readRam(proc: File, appPid: Int, appUid: Int): MonitorSnapshot {
        val reader = ProcReader(currentCoroutineContext())
        val appPidName = appPid.toString()
        val app = reader.resident(File(proc, appPidName))
        val names = proc.list() ?: return MonitorSnapshot(app = app)
        var other: RamReading = RamReading.Stopped
        var pi: RamReading = RamReading.Stopped
        var unidentified = false
        for (name in names) {
            currentCoroutineContext().ensureActive()
            if (name.toIntOrNull() == null || name == appPidName) continue
            val directory = File(proc, name)
            val uid = captureResult({}) { Os.stat(directory.absolutePath).st_uid }.getOrElse { continue }
            if (uid != appUid) continue
            val runtime = reader.runtime(directory)
            if (runtime == null) {
                if (directory.exists()) unidentified = true
                continue
            }
            when (runtime) {
                RuntimeProcess.Pi -> pi = addRam(pi, reader.resident(directory))
                RuntimeProcess.Other -> other = addRam(other, reader.resident(directory))
            }
        }
        return MonitorSnapshot(
            app = app,
            other = if (unidentified) RamReading.Unavailable else other,
            pi = if (unidentified) RamReading.Unavailable else pi,
        )
    }

    suspend fun disk(): Result<DiskSnapshot, String> = withContext(dispatchers.io) {
        captureResult("Could not read storage usage.") { readDisk() }
    }

    suspend fun projectDisk(folder: String): Result<DiskReading, String> {
        if (!isValidPathSegment(folder)) return Result.Failure("Invalid project folder.")
        return withContext(dispatchers.io) {
            val sessionId = projectStore.sessionIdForCwd(projectCwd(folder)).getOrElse {
                return@withContext Result.Success(DiskReading.Unavailable)
            }
            if (sessionId != null && !isValidPathSegment(sessionId)) {
                return@withContext Result.Success(DiskReading.Unavailable)
            }
            captureResult("Could not read project storage usage.") { readProjectDisk(folder, sessionId) }
        }
    }

    private suspend fun readProjectDisk(folder: String, sessionId: String?): DiskReading {
        val coroutineContext = currentCoroutineContext()
        val dataRoot = when (val resolved = verifyDirectoryPath(context.dataDir, listOf("files", "linux", "data"), coroutineContext)) {
            DirectoryStatus.Missing -> return DiskReading.Used(0L)
            DirectoryStatus.Unavailable -> return DiskReading.Unavailable
            is DirectoryStatus.Present -> resolved.directory
        }
        val pending = ArrayDeque<File>()
        val targets = listOfNotNull("projects" to folder, sessionId?.let { "sessions" to it })
        for ((parentName, entryName) in targets) {
            when (val parent = statDirectory(File(dataRoot, parentName), coroutineContext)) {
                DirectoryStatus.Missing -> Unit
                DirectoryStatus.Unavailable -> return DiskReading.Unavailable
                is DirectoryStatus.Present -> pending.add(File(parent.directory, entryName))
            }
        }
        var bytes = 0L
        val visited = HashSet<Pair<Long, Long>>()
        while (pending.isNotEmpty()) {
            coroutineContext.ensureActive()
            val file = pending.removeFirst()
            val stat = try {
                Os.lstat(file.absolutePath)
            } catch (error: ErrnoException) {
                if (error.errno == OsConstants.ENOENT) continue
                return DiskReading.Unavailable
            } catch (_: SecurityException) {
                return DiskReading.Unavailable
            }
            if (!visited.add(stat.st_dev to stat.st_ino)) continue
            bytes += stat.st_blocks * 512L
            if (OsConstants.S_ISDIR(stat.st_mode)) {
                val children = try { file.listFiles() } catch (_: SecurityException) { null }
                    ?: return DiskReading.Unavailable
                for (child in children) pending.add(child)
            }
        }
        return DiskReading.Used(bytes)
    }

    private fun verifyDirectoryPath(base: File, segments: List<String>, coroutineContext: CoroutineContext): DirectoryStatus {
        var current = base
        for (index in 0..segments.size) {
            if (index > 0) current = File(current, segments[index - 1])
            val checked = statDirectory(current, coroutineContext)
            if (checked !is DirectoryStatus.Present) return checked
        }
        return DirectoryStatus.Present(current)
    }

    private fun statDirectory(file: File, coroutineContext: CoroutineContext): DirectoryStatus {
        coroutineContext.ensureActive()
        val stat = try {
            Os.lstat(file.absolutePath)
        } catch (error: ErrnoException) {
            return if (error.errno == OsConstants.ENOENT) DirectoryStatus.Missing else DirectoryStatus.Unavailable
        } catch (_: SecurityException) {
            return DirectoryStatus.Unavailable
        }
        return if (OsConstants.S_ISDIR(stat.st_mode)) DirectoryStatus.Present(file) else DirectoryStatus.Missing
    }

    private suspend fun readDisk(): DiskSnapshot {
        val dataDirectory = context.dataDir
        val packagePaths = listOf(File(context.applicationInfo.sourceDir)) + context.applicationInfo.splitSourceDirs.orEmpty().map(::File) + File(context.applicationInfo.nativeLibraryDir)
        val coroutineContext = currentCoroutineContext()
        val environments = File(dataDirectory, "files/linux/environments")
        val roots = mutableMapOf(
            File(dataDirectory, "files/linux/data/sessions") to DiskCategory.Bots,
            File(dataDirectory, "files/linux/data/projects") to DiskCategory.Bots,
            File(dataDirectory, "files/linux/data/workspace") to DiskCategory.Bots,
            environments to DiskCategory.Sandbox,
            File(dataDirectory, "files/pi") to DiskCategory.Pi,
        )
        val bytes = LongArray(DiskCategory.entries.size)
        val unavailable = BooleanArray(DiskCategory.entries.size)
        val visited = HashSet<Pair<Long, Long>>()
        val pending = ArrayDeque<Pair<File, DiskCategory>>()
        pending.add(dataDirectory to DiskCategory.Other)
        packagePaths.forEach { pending.add(it to DiskCategory.Other) }
        fun markUnavailable(file: File, category: DiskCategory) {
            unavailable[category.ordinal] = true
            if (file == environments || environments.path.startsWith(file.path + File.separator)) {
                unavailable[DiskCategory.Pi.ordinal] = true
            }
            for ((root, affected) in roots) {
                if (root.path.startsWith(file.path + File.separator)) unavailable[affected.ordinal] = true
            }
        }
        while (pending.isNotEmpty()) {
            coroutineContext.ensureActive()
            val (file, inheritedCategory) = pending.removeFirst()
            if (file.parentFile == environments) {
                roots[File(file, "opt/pi")] = DiskCategory.Pi
                roots[File(file, "opt/mybot")] = DiskCategory.Pi
            }
            val category = roots[file] ?: inheritedCategory
            val stat = try {
                Os.lstat(file.absolutePath)
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.ENOENT) markUnavailable(file, category)
                continue
            } catch (_: SecurityException) {
                markUnavailable(file, category)
                continue
            }
            if (!visited.add(stat.st_dev to stat.st_ino)) continue
            bytes[category.ordinal] += stat.st_blocks * 512L
            val isHostMountPlaceholder = stat.st_mode == OsConstants.S_IFDIR && file.name == HOST_MOUNT_DIRECTORY &&
                file.parentFile?.parentFile == environments
            if (isHostMountPlaceholder) continue
            if (OsConstants.S_ISDIR(stat.st_mode)) {
                val children = try { file.listFiles() } catch (_: SecurityException) { null }
                if (children == null) markUnavailable(file, category)
                else for (child in children) pending.add(child to category)
            }
        }
        fun reading(category: DiskCategory): DiskReading =
            if (unavailable[category.ordinal]) DiskReading.Unavailable else DiskReading.Used(bytes[category.ordinal])
        return DiskSnapshot(bots = reading(DiskCategory.Bots), pi = reading(DiskCategory.Pi),
            sandbox = reading(DiskCategory.Sandbox), other = reading(DiskCategory.Other))
    }

    private fun addRam(total: RamReading, reading: RamReading): RamReading = when {
        total == RamReading.Unavailable || reading == RamReading.Unavailable -> RamReading.Unavailable
        total is RamReading.Resident && reading is RamReading.Resident -> RamReading.Resident(total.kibibytes + reading.kibibytes)
        else -> reading
    }
}

private enum class RuntimeProcess { Pi, Other }

private sealed interface DirectoryStatus {
    data class Present(val directory: File) : DirectoryStatus
    data object Missing : DirectoryStatus
    data object Unavailable : DirectoryStatus
}

private fun isValidPathSegment(segment: String): Boolean =
    segment.isNotBlank() && segment != "." && segment != ".." && segment.none { it == '/' || it == '\\' || it.isISOControl() }

private class ProcReader(private val context: CoroutineContext) {
    private val buffer = ByteArray(512)
    private lateinit var input: FileInputStream
    private var position = 0
    private var limit = 0

    fun resident(directory: File): RamReading =
        readFile(directory, "status", ::readResident)?.let(RamReading::Resident) ?: RamReading.Unavailable

    fun runtime(directory: File): RuntimeProcess? = readFile(directory, "cmdline", ::readRuntime)

    private inline fun <T> readFile(directory: File, name: String, parse: () -> T): T? = try {
        FileInputStream(File(directory, name)).use {
            input = it
            position = 0
            limit = 0
            parse()
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun readByte(): Int {
        if (position == limit) {
            context.ensureActive()
            limit = input.read(buffer)
            position = 0
            if (limit < 0) {
                limit = 0
                return -1
            }
        }
        return buffer[position++].toInt() and 255
    }

    private fun readResident(): Long? {
        val prefix = "VmRSS:"
        var matched = 0
        while (true) {
            val byte = readByte()
            if (byte < 0) return null
            if (byte == 10) {
                matched = 0
            } else if (matched >= 0) {
                matched = if (byte == prefix[matched].code) matched + 1 else -1
                if (matched == prefix.length) return readKibibytes()
            }
        }
    }

    private fun readKibibytes(): Long? {
        var byte = readByte()
        while (byte == 32 || byte == 9) byte = readByte()
        if (byte !in 48..57) return null
        var value = 0L
        while (byte in 48..57) {
            val digit = byte - 48
            if (value > (Long.MAX_VALUE - digit) / 10) return null
            value = value * 10 + digit
            byte = readByte()
        }
        if (byte != 32 && byte != 9) return null
        while (byte == 32 || byte == 9) byte = readByte()
        if (byte != 107 || readByte() != 66) return null
        byte = readByte()
        while (byte == 32 || byte == 9 || byte == 13) byte = readByte()
        return if (byte == 10 || byte < 0) value else null
    }

    private fun readRuntime(): RuntimeProcess {
        val node = "node"
        var nodeMatched = 0
        while (true) {
            val byte = readByte()
            if (byte < 0) return RuntimeProcess.Other
            if (byte == 0) break
            nodeMatched = if (byte == 47) 0 else match(node, nodeMatched, byte)
        }
        if (nodeMatched != node.length) return RuntimeProcess.Other
        val host = "/opt/mybot/host.mjs"
        var matched = 0
        while (true) {
            val byte = readByte()
            if (byte < 0) return RuntimeProcess.Other
            if (byte == 0) {
                if (matched == host.length) return RuntimeProcess.Pi
                matched = 0
            } else {
                matched = match(host, matched, byte)
            }
        }
    }

    private fun match(expected: String, matched: Int, byte: Int): Int =
        if (matched in expected.indices && byte == expected[matched].code) matched + 1 else -1
}
