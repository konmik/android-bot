package com.zoffl.mybot.gateway.monitor

import com.zoffl.mybot.util.AppDispatchers
import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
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
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

class DeviceSystemMonitor(
    private val context: Context,
    private val projectStore: ProjectStore,
    private val dispatchers: AppDispatchers,
) {
    private enum class DiskCategory { Bots, Pi, Sandbox, Other }

    private class RamAccumulator(
        var other: RamReading = RamReading.Stopped,
        var pi: RamReading = RamReading.Stopped,
        var unidentified: Boolean = false,
    )

    private sealed interface LstatOutcome {
        data class Present(val stat: StructStat) : LstatOutcome
        data object Missing : LstatOutcome
        data object Failed : LstatOutcome
    }

    private class DiskScanState(
        val environments: File,
        val roots: MutableMap<File, DiskCategory>,
        val bytes: LongArray = LongArray(DiskCategory.entries.size),
        val unavailable: BooleanArray = BooleanArray(DiskCategory.entries.size),
        val visited: HashSet<Pair<Long, Long>> = HashSet(),
        val pending: ArrayDeque<Pair<File, DiskCategory>> = ArrayDeque(),
    )

    fun observeRam(waitFirst: Boolean = false): Flow<Result<MonitorSnapshot, String>> = flow {
        streamRam(waitFirst)
    }

    private suspend fun FlowCollector<Result<MonitorSnapshot, String>>.streamRam(waitFirst: Boolean) {
        if (waitFirst) delay(2.seconds)
        while (currentCoroutineContext().isActive) {
            emitRamAndWait()
        }
    }

    private suspend fun FlowCollector<Result<MonitorSnapshot, String>>.emitRamAndWait() {
        val snapshot = ram()
        currentCoroutineContext().ensureActive()
        emit(snapshot)
        delay(2.seconds)
    }

    suspend fun ram(): Result<MonitorSnapshot, String> = withContext(dispatchers.io) {
        captureResult("Could not read memory usage.") {
            readRam(File("/proc"), Process.myPid(), Process.myUid())
        }
    }

    private suspend fun readRam(proc: File, appPid: Int, appUid: Int): MonitorSnapshot {
        val context = currentCoroutineContext()
        val reader = ProcReader(context)
        val appPidName = appPid.toString()
        val app = reader.resident(File(proc, appPidName))
        val names = proc.list() ?: return MonitorSnapshot(app = app)
        val totals = RamAccumulator()
        for (name in names) {
            context.ensureActive()
            accumulateProcessRam(proc, name, appPidName, appUid, reader, totals)
        }
        return buildMonitorSnapshot(app, totals)
    }

    private fun accumulateProcessRam(
        proc: File,
        name: String,
        appPidName: String,
        appUid: Int,
        reader: ProcReader,
        totals: RamAccumulator,
    ) {
        if (name.toIntOrNull() == null || name == appPidName) return
        val directory = File(proc, name)
        if (readProcessUid(directory) != appUid) return
        recordRuntimeRam(reader.runtime(directory), directory, reader, totals)
    }

    private fun readProcessUid(directory: File): Int? =
        captureResult({}) { Os.stat(directory.absolutePath).st_uid }.getOrElse { null }

    private fun recordRuntimeRam(
        runtime: RuntimeProcess?,
        directory: File,
        reader: ProcReader,
        totals: RamAccumulator,
    ) {
        if (runtime == null) {
            if (directory.exists()) totals.unidentified = true
            return
        }
        if (runtime == RuntimeProcess.Pi) totals.pi = addRam(totals.pi, reader.resident(directory))
        else totals.other = addRam(totals.other, reader.resident(directory))
    }

    private fun buildMonitorSnapshot(app: RamReading, totals: RamAccumulator): MonitorSnapshot = MonitorSnapshot(
        app = app,
        other = if (totals.unidentified) RamReading.Unavailable else totals.other,
        pi = if (totals.unidentified) RamReading.Unavailable else totals.pi,
    )

    suspend fun disk(): Result<DiskSnapshot, String> = withContext(dispatchers.io) {
        captureResult("Could not read storage usage.") { readDisk() }
    }

    suspend fun projectDisk(folder: String): Result<DiskReading, String> {
        if (!isValidPathSegment(folder)) return Result.Failure("Invalid project folder.")
        return withContext(dispatchers.io) {
            readProjectDiskOnIo(folder)
        }
    }

    private suspend fun readProjectDiskOnIo(folder: String): Result<DiskReading, String> {
        val sessionId = projectStore.sessionIdForCwd(projectCwd(folder)).getOrElse {
            return Result.Success(DiskReading.Unavailable)
        }
        if (sessionId != null && !isValidPathSegment(sessionId)) {
            return Result.Success(DiskReading.Unavailable)
        }
        return captureResult("Could not read project storage usage.") { readProjectDisk(folder, sessionId) }
    }

    private suspend fun readProjectDisk(folder: String, sessionId: String?): DiskReading {
        val coroutineContext = currentCoroutineContext()
        val dataRoot = when (val resolved = verifyDirectoryPath(context.dataDir, listOf("files", "linux", "data"), coroutineContext)) {
            DirectoryStatus.Missing -> return DiskReading.Used(0L)
            DirectoryStatus.Unavailable -> return DiskReading.Unavailable
            is DirectoryStatus.Present -> resolved.directory
        }
        val pending = collectProjectTargets(dataRoot, folder, sessionId, coroutineContext)
            ?: return DiskReading.Unavailable
        return sumProjectBytes(pending, coroutineContext)
    }

    private fun collectProjectTargets(
        dataRoot: File,
        folder: String,
        sessionId: String?,
        coroutineContext: CoroutineContext,
    ): ArrayDeque<File>? {
        val pending = ArrayDeque<File>()
        if (!addProjectTarget(pending, dataRoot, "projects", folder, coroutineContext)) return null
        if (sessionId != null && !addProjectTarget(pending, dataRoot, "sessions", sessionId, coroutineContext)) return null
        return pending
    }

    private fun addProjectTarget(
        pending: ArrayDeque<File>,
        dataRoot: File,
        parentName: String,
        entryName: String,
        coroutineContext: CoroutineContext,
    ): Boolean = when (val parent = statDirectory(File(dataRoot, parentName), coroutineContext)) {
        DirectoryStatus.Missing -> true
        DirectoryStatus.Unavailable -> false
        is DirectoryStatus.Present -> {
            pending.add(File(parent.directory, entryName))
            true
        }
    }

    private fun sumProjectBytes(pending: ArrayDeque<File>, coroutineContext: CoroutineContext): DiskReading {
        var bytes = 0L
        val visited = HashSet<Pair<Long, Long>>()
        while (pending.isNotEmpty()) {
            coroutineContext.ensureActive()
            val added = processProjectEntry(pending.removeFirst(), pending, visited)
            if (added < 0L) return DiskReading.Unavailable
            bytes += added
        }
        return DiskReading.Used(bytes)
    }

    private fun processProjectEntry(
        file: File,
        pending: ArrayDeque<File>,
        visited: HashSet<Pair<Long, Long>>,
    ): Long = when (val outcome = lstatFile(file)) {
        LstatOutcome.Missing -> 0L
        LstatOutcome.Failed -> -1L
        is LstatOutcome.Present -> recordProjectStat(file, outcome.stat, pending, visited)
    }

    private fun recordProjectStat(
        file: File,
        stat: StructStat,
        pending: ArrayDeque<File>,
        visited: HashSet<Pair<Long, Long>>,
    ): Long {
        if (!visited.add(stat.st_dev to stat.st_ino)) return 0L
        if (OsConstants.S_ISDIR(stat.st_mode) && !enqueueProjectChildren(file, pending)) return -1L
        return stat.st_blocks * 512L
    }

    private fun enqueueProjectChildren(file: File, pending: ArrayDeque<File>): Boolean {
        val children = listFilesSafely(file) ?: return false
        for (child in children) pending.add(child)
        return true
    }

    private fun lstatFile(file: File): LstatOutcome = try {
        LstatOutcome.Present(Os.lstat(file.absolutePath))
    } catch (error: ErrnoException) {
        if (error.errno == OsConstants.ENOENT) LstatOutcome.Missing else LstatOutcome.Failed
    } catch (_: SecurityException) {
        LstatOutcome.Failed
    }

    private fun listFilesSafely(file: File): Array<File>? = try {
        file.listFiles()
    } catch (_: SecurityException) {
        null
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
        return when (val outcome = lstatFile(file)) {
            LstatOutcome.Missing -> DirectoryStatus.Missing
            LstatOutcome.Failed -> DirectoryStatus.Unavailable
            is LstatOutcome.Present -> {
                if (OsConstants.S_ISDIR(outcome.stat.st_mode)) DirectoryStatus.Present(file) else DirectoryStatus.Missing
            }
        }
    }

    private suspend fun readDisk(): DiskSnapshot {
        val coroutineContext = currentCoroutineContext()
        val state = createDiskScanState()
        while (state.pending.isNotEmpty()) {
            coroutineContext.ensureActive()
            processDiskEntry(state)
        }
        return buildDiskSnapshot(state)
    }

    private fun createDiskScanState(): DiskScanState {
        val dataDirectory = context.dataDir
        val environments = File(dataDirectory, "files/linux/environments")
        val roots = mutableMapOf(
            File(dataDirectory, "files/linux/data/sessions") to DiskCategory.Bots,
            File(dataDirectory, "files/linux/data/projects") to DiskCategory.Bots,
            File(dataDirectory, "files/linux/data/workspace") to DiskCategory.Bots,
            environments to DiskCategory.Sandbox,
            File(dataDirectory, "files/pi") to DiskCategory.Pi,
        )
        val state = DiskScanState(environments, roots)
        seedPendingDiskPaths(state, dataDirectory)
        return state
    }

    private fun seedPendingDiskPaths(state: DiskScanState, dataDirectory: File) {
        state.pending.add(dataDirectory to DiskCategory.Other)
        state.pending.add(File(context.applicationInfo.sourceDir) to DiskCategory.Other)
        for (split in context.applicationInfo.splitSourceDirs.orEmpty()) {
            state.pending.add(File(split) to DiskCategory.Other)
        }
        state.pending.add(File(context.applicationInfo.nativeLibraryDir) to DiskCategory.Other)
    }

    private fun processDiskEntry(state: DiskScanState) {
        val (file, inheritedCategory) = state.pending.removeFirst()
        registerEnvironmentRoots(state, file)
        val category = state.roots[file] ?: inheritedCategory
        when (val outcome = lstatFile(file)) {
            LstatOutcome.Missing -> Unit
            LstatOutcome.Failed -> markDiskUnavailable(state, file, category)
            is LstatOutcome.Present -> recordDiskStat(state, file, category, outcome.stat)
        }
    }

    private fun registerEnvironmentRoots(state: DiskScanState, file: File) {
        if (file.parentFile != state.environments) return
        state.roots[File(file, "opt/pi")] = DiskCategory.Pi
        state.roots[File(file, "opt/mybot")] = DiskCategory.Pi
    }

    private fun recordDiskStat(state: DiskScanState, file: File, category: DiskCategory, stat: StructStat) {
        if (!state.visited.add(stat.st_dev to stat.st_ino)) return
        state.bytes[category.ordinal] += stat.st_blocks * 512L
        if (isHostMountPlaceholder(stat, file, state.environments)) return
        if (OsConstants.S_ISDIR(stat.st_mode)) enqueueDiskChildren(state, file, category)
    }

    private fun isHostMountPlaceholder(stat: StructStat, file: File, environments: File): Boolean =
        stat.st_mode == OsConstants.S_IFDIR && file.name == HOST_MOUNT_DIRECTORY && file.parentFile?.parentFile == environments

    private fun enqueueDiskChildren(state: DiskScanState, file: File, category: DiskCategory) {
        val children = listFilesSafely(file)
        if (children == null) {
            markDiskUnavailable(state, file, category)
            return
        }
        for (child in children) state.pending.add(child to category)
    }

    private fun markDiskUnavailable(state: DiskScanState, file: File, category: DiskCategory) {
        state.unavailable[category.ordinal] = true
        if (file == state.environments || state.environments.path.startsWith(file.path + File.separator)) {
            state.unavailable[DiskCategory.Pi.ordinal] = true
        }
        for ((root, affected) in state.roots) {
            if (root.path.startsWith(file.path + File.separator)) state.unavailable[affected.ordinal] = true
        }
    }

    private fun buildDiskSnapshot(state: DiskScanState): DiskSnapshot = DiskSnapshot(
        bots = diskReadingFor(state, DiskCategory.Bots),
        pi = diskReadingFor(state, DiskCategory.Pi),
        sandbox = diskReadingFor(state, DiskCategory.Sandbox),
        other = diskReadingFor(state, DiskCategory.Other),
    )

    private fun diskReadingFor(state: DiskScanState, category: DiskCategory): DiskReading =
        if (state.unavailable[category.ordinal]) DiskReading.Unavailable else DiskReading.Used(state.bytes[category.ordinal])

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

private fun isValidPathSegment(segment: String): Boolean {
    if (segment.isBlank() || segment == "." || segment == "..") return false
    return hasNoPathSeparators(segment)
}

private fun hasNoPathSeparators(segment: String): Boolean {
    for (ch in segment) {
        if (isInvalidPathChar(ch)) return false
    }
    return true
}

private fun isInvalidPathChar(ch: Char): Boolean = ch == '/' || ch == '\\' || ch.isISOControl()

private class ProcReader(private val context: CoroutineContext) {
    private val buffer = ByteArray(512)
    private lateinit var input: FileInputStream
    private var position = 0
    private var limit = 0
    private var lastByte = -1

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
        val start = skipHorizontalWhitespace(readByte())
        if (start !in 48..57) return null
        val value = readUnsignedLong(start) ?: return null
        return if (consumeKbSuffix(lastByte)) value else null
    }

    private fun readUnsignedLong(initial: Int): Long? {
        var byte = initial
        var value = 0L
        while (byte in 48..57) {
            val digit = byte - 48
            if (value > (Long.MAX_VALUE - digit) / 10) return null
            value = value * 10 + digit
            byte = readByte()
        }
        lastByte = byte
        return value
    }

    private fun consumeKbSuffix(initial: Int): Boolean {
        if (!isHorizontalSpace(initial)) return false
        if (!consumeKbToken(skipHorizontalWhitespace(initial))) return false
        return isLineEnd(skipTrailingWhitespace(readByte()))
    }

    private fun consumeKbToken(first: Int): Boolean = first == 107 && readByte() == 66

    private fun skipHorizontalWhitespace(initial: Int): Int {
        var byte = initial
        while (isHorizontalSpace(byte)) byte = readByte()
        return byte
    }

    private fun skipTrailingWhitespace(initial: Int): Int {
        var byte = initial
        while (isTrailingSpace(byte)) byte = readByte()
        return byte
    }

    private fun isHorizontalSpace(byte: Int): Boolean = byte == 32 || byte == 9

    private fun isTrailingSpace(byte: Int): Boolean = byte == 32 || byte == 9 || byte == 13

    private fun isLineEnd(byte: Int): Boolean = byte == 10 || byte < 0

    private fun readRuntime(): RuntimeProcess {
        if (!matchesNodeExecutable()) return RuntimeProcess.Other
        return scanHostArgument()
    }

    private fun matchesNodeExecutable(): Boolean {
        val node = "node"
        var nodeMatched = 0
        while (true) {
            val byte = readByte()
            if (byte < 0) return false
            if (byte == 0) return nodeMatched == node.length
            nodeMatched = stepExecutableMatch(node, nodeMatched, byte)
        }
    }

    private fun stepExecutableMatch(node: String, matched: Int, byte: Int): Int =
        if (byte == 47) 0 else match(node, matched, byte)

    private fun scanHostArgument(): RuntimeProcess {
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
