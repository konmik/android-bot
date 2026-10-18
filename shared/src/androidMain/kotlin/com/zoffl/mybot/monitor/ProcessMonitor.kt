package com.zoffl.mybot.monitor

import android.os.Process
import android.system.Os
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class ProcessMonitor(
    private val proc: File = File("/proc"),
    private val appPid: Int = Process.myPid(),
    private val appUid: Int = Process.myUid(),
) {
    suspend fun load(): MonitorSnapshot = withContext(Dispatchers.IO) {
        val app = resident(File(proc, appPid.toString()))
        val directories = proc.listFiles() ?: return@withContext MonitorSnapshot(app = app)
        var proot: RamReading = RamReading.Stopped
        var pi: RamReading = RamReading.Stopped
        var unidentified = false
        for (directory in directories) {
            currentCoroutineContext().ensureActive()
            if (directory.name.toIntOrNull() == null || directory.name == appPid.toString()) continue
            val uid = runCatching { Os.stat(directory.absolutePath).st_uid }.getOrNull() ?: continue
            if (uid != appUid) continue
            val arguments = runCatching { File(directory, "cmdline").readText().split('\u0000').filter { it.isNotEmpty() } }.getOrNull()
            if (arguments == null) {
                if (directory.exists()) unidentified = true
                continue
            }
            val executable = arguments.firstOrNull()?.substringAfterLast('/')
            when {
                executable == "libproot_exec.so" -> proot = add(proot, resident(directory))
                executable == "node" && "/opt/mybot/worker.mjs" in arguments -> pi = add(pi, resident(directory))
            }
        }
        MonitorSnapshot(
            app = app,
            proot = if (unidentified) RamReading.Unavailable else proot,
            pi = if (unidentified) RamReading.Unavailable else pi,
        )
    }

    private fun resident(directory: File): RamReading {
        val kibibytes = runCatching {
            File(directory, "status").useLines { lines ->
                lines.firstOrNull { it.startsWith("VmRSS:") }
                    ?.substringAfter(':')?.trim()?.split(Regex("\\s+"))
                    ?.takeIf { it.size == 2 && it[1] == "kB" }
                    ?.first()?.toLongOrNull()?.takeIf { it >= 0 }
            }
        }.getOrNull()
        return kibibytes?.let(RamReading::Resident) ?: RamReading.Unavailable
    }

    private fun add(total: RamReading, reading: RamReading): RamReading = when {
        total == RamReading.Unavailable || reading == RamReading.Unavailable -> RamReading.Unavailable
        total is RamReading.Resident && reading is RamReading.Resident -> RamReading.Resident(total.kibibytes + reading.kibibytes)
        else -> reading
    }
}
