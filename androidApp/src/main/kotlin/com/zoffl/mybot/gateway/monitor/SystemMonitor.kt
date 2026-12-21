package com.zoffl.mybot.gateway.monitor

import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.HOST_MOUNT_DIRECTORY
import com.zoffl.mybot.stateful.projects.projectCwd
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.io.File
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
            readProcRam(File("/proc"), Process.myPid(), Process.myUid())
        }
    }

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
}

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
