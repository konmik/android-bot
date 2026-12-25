package com.zoffl.android.bot.gateway.monitor

import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.HOST_MOUNT_DIRECTORY
import com.zoffl.android.bot.stateful.projects.projectCwd
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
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

    private enum class ProjectDiskCategory { Folder, Session, Images }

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

    private class ProjectDiskScanState(
        val roots: MutableMap<File, ProjectDiskCategory> = mutableMapOf(),
        val bytes: LongArray = LongArray(ProjectDiskCategory.entries.size),
        val unavailable: BooleanArray = BooleanArray(ProjectDiskCategory.entries.size),
        val visited: HashSet<Pair<Long, Long>> = HashSet(),
        val pending: ArrayDeque<Pair<File, ProjectDiskCategory>> = ArrayDeque(),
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

    suspend fun projectDisk(folder: String): Result<ProjectDiskSnapshot, String> {
        if (!isValidPathSegment(folder)) return Result.Failure("Invalid project folder.")
        return withContext(dispatchers.io) {
            readProjectDiskOnIo(folder)
        }
    }

    private suspend fun readProjectDiskOnIo(folder: String): Result<ProjectDiskSnapshot, String> {
        val sessionIds = projectStore.sessionIdsForCwd(projectCwd(folder)).getOrElse {
            return Result.Success(ProjectDiskSnapshot())
        }
        if (sessionIds.any { !isValidPathSegment(it) }) {
            return Result.Success(ProjectDiskSnapshot())
        }
        return captureResult("Could not read project storage usage.") { readProjectDisk(folder, sessionIds) }
    }

    private suspend fun readProjectDisk(folder: String, sessionIds: List<String>): ProjectDiskSnapshot {
        val coroutineContext = currentCoroutineContext()
        val dataRoot = when (val resolved = verifyDirectoryPath(context.dataDir, listOf("files", "linux", "data"), coroutineContext)) {
            DirectoryStatus.Missing -> return emptyProjectDiskSnapshot()
            DirectoryStatus.Unavailable -> return ProjectDiskSnapshot()
            is DirectoryStatus.Present -> resolved.directory
        }
        val state = ProjectDiskScanState()
        seedProjectFolderPath(state, dataRoot, folder, coroutineContext)
        seedProjectSessionPaths(state, dataRoot, sessionIds, coroutineContext)
        while (state.pending.isNotEmpty()) {
            coroutineContext.ensureActive()
            processProjectDiskEntry(state)
        }
        return buildProjectDiskSnapshot(state)
    }

    private fun emptyProjectDiskSnapshot(): ProjectDiskSnapshot = ProjectDiskSnapshot(
        folder = DiskReading.Used(0L),
        session = DiskReading.Used(0L),
        images = DiskReading.Used(0L),
    )

    private fun seedProjectFolderPath(
        state: ProjectDiskScanState,
        dataRoot: File,
        folder: String,
        coroutineContext: CoroutineContext,
    ) {
        when (val parent = statDirectory(File(dataRoot, "projects"), coroutineContext)) {
            DirectoryStatus.Missing -> Unit
            DirectoryStatus.Unavailable -> state.unavailable[ProjectDiskCategory.Folder.ordinal] = true
            is DirectoryStatus.Present -> state.pending.add(File(parent.directory, folder) to ProjectDiskCategory.Folder)
        }
    }

    private fun seedProjectSessionPaths(
        state: ProjectDiskScanState,
        dataRoot: File,
        sessionIds: List<String>,
        coroutineContext: CoroutineContext,
    ) {
        if (sessionIds.isEmpty()) return
        when (val parent = statDirectory(File(dataRoot, "sessions"), coroutineContext)) {
            DirectoryStatus.Missing -> Unit
            DirectoryStatus.Unavailable -> markProjectSessionsUnavailable(state)
            is DirectoryStatus.Present -> enqueueProjectSessions(state, parent.directory, sessionIds)
        }
    }

    private fun markProjectSessionsUnavailable(state: ProjectDiskScanState) {
        state.unavailable[ProjectDiskCategory.Session.ordinal] = true
        state.unavailable[ProjectDiskCategory.Images.ordinal] = true
    }

    private fun enqueueProjectSessions(
        state: ProjectDiskScanState,
        sessionsDir: File,
        sessionIds: List<String>,
    ) {
        for (sessionId in sessionIds) {
            val sessionDir = File(sessionsDir, sessionId)
            state.roots[File(sessionDir, "attachments")] = ProjectDiskCategory.Images
            state.pending.add(sessionDir to ProjectDiskCategory.Session)
        }
    }

    private fun processProjectDiskEntry(state: ProjectDiskScanState) {
        val (file, inheritedCategory) = state.pending.removeFirst()
        val category = state.roots[file] ?: inheritedCategory
        when (val outcome = lstatFile(file)) {
            LstatOutcome.Missing -> Unit
            LstatOutcome.Failed -> markProjectDiskUnavailable(state, file, category)
            is LstatOutcome.Present -> recordProjectDiskStat(state, file, category, outcome.stat)
        }
    }

    private fun recordProjectDiskStat(
        state: ProjectDiskScanState,
        file: File,
        category: ProjectDiskCategory,
        stat: StructStat,
    ) {
        if (!state.visited.add(stat.st_dev to stat.st_ino)) return
        state.bytes[category.ordinal] += stat.st_blocks * 512L
        if (OsConstants.S_ISDIR(stat.st_mode)) enqueueProjectDiskChildren(state, file, category)
    }

    private fun enqueueProjectDiskChildren(
        state: ProjectDiskScanState,
        file: File,
        category: ProjectDiskCategory,
    ) {
        val children = listFilesSafely(file)
        if (children == null) {
            markProjectDiskUnavailable(state, file, category)
            return
        }
        for (child in children) state.pending.add(child to category)
    }

    private fun markProjectDiskUnavailable(
        state: ProjectDiskScanState,
        file: File,
        category: ProjectDiskCategory,
    ) {
        state.unavailable[category.ordinal] = true
        val prefix = file.path + File.separator
        for ((root, affected) in state.roots) {
            if (root == file || root.path.startsWith(prefix)) {
                state.unavailable[affected.ordinal] = true
            }
        }
    }

    private fun buildProjectDiskSnapshot(state: ProjectDiskScanState): ProjectDiskSnapshot = ProjectDiskSnapshot(
        folder = projectDiskReadingFor(state, ProjectDiskCategory.Folder),
        session = projectDiskReadingFor(state, ProjectDiskCategory.Session),
        images = projectDiskReadingFor(state, ProjectDiskCategory.Images),
    )

    private fun projectDiskReadingFor(state: ProjectDiskScanState, category: ProjectDiskCategory): DiskReading =
        if (state.unavailable[category.ordinal]) DiskReading.Unavailable else DiskReading.Used(state.bytes[category.ordinal])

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
        state.roots[File(file, "opt/com.zoffl.android.bot")] = DiskCategory.Pi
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
