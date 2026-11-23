package com.zoffl.mybot.gateway.monitor

import android.content.Context

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.zoffl.mybot.gateway.runtime.HOST_MOUNT_DIRECTORY
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class DiskMonitor(private val context: Context, private val ioDispatcher: CoroutineDispatcher) {
    private enum class Category { Bots, Pi, Sandbox, Other }

    suspend fun load(): DiskSnapshot = withContext(ioDispatcher) {
        val dataDirectory = context.dataDir
        val packagePaths = listOf(File(context.applicationInfo.sourceDir)) + context.applicationInfo.splitSourceDirs.orEmpty().map(::File) + File(context.applicationInfo.nativeLibraryDir)
        val context = currentCoroutineContext()
        val environments = File(dataDirectory, "files/linux/environments")
        val roots = mutableMapOf(
            File(dataDirectory, "files/linux/data/sessions") to Category.Bots,
            File(dataDirectory, "files/linux/data/projects") to Category.Bots,
            File(dataDirectory, "files/linux/data/workspace") to Category.Bots,
            environments to Category.Sandbox,
            File(dataDirectory, "files/pi") to Category.Pi,
        )
        val bytes = LongArray(Category.entries.size)
        val unavailable = BooleanArray(Category.entries.size)
        val visited = HashSet<Pair<Long, Long>>()
        val pending = ArrayDeque<Pair<File, Category>>()
        pending.add(dataDirectory to Category.Other)
        packagePaths.forEach { pending.add(it to Category.Other) }
        fun markUnavailable(file: File, category: Category) {
            unavailable[category.ordinal] = true
            if (file == environments || environments.path.startsWith(file.path + File.separator)) {
                unavailable[Category.Pi.ordinal] = true
            }
            for ((root, affected) in roots) {
                if (root.path.startsWith(file.path + File.separator)) unavailable[affected.ordinal] = true
            }
        }
        while (pending.isNotEmpty()) {
            context.ensureActive()
            val (file, inheritedCategory) = pending.removeFirst()
            if (file.parentFile == environments) {
                roots[File(file, "opt/pi")] = Category.Pi
                roots[File(file, "opt/mybot")] = Category.Pi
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
        fun reading(category: Category): DiskReading =
            if (unavailable[category.ordinal]) DiskReading.Unavailable else DiskReading.Used(bytes[category.ordinal])
        DiskSnapshot(bots = reading(Category.Bots), pi = reading(Category.Pi),
            sandbox = reading(Category.Sandbox), other = reading(Category.Other))
    }
}
