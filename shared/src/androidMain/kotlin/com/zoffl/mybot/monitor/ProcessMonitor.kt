package com.zoffl.mybot.monitor

import android.os.Process
import android.system.Os
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlin.coroutines.CoroutineContext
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
        val reader = ProcReader(currentCoroutineContext())
        val appPidName = appPid.toString()
        val app = reader.resident(File(proc, appPidName))
        val names = proc.list() ?: return@withContext MonitorSnapshot(app = app)
        var proot: RamReading = RamReading.Stopped
        var pi: RamReading = RamReading.Stopped
        var unidentified = false
        for (name in names) {
            currentCoroutineContext().ensureActive()
            if (name.toIntOrNull() == null || name == appPidName) continue
            val directory = File(proc, name)
            val uid = runCatching { Os.stat(directory.absolutePath).st_uid }.getOrNull() ?: continue
            if (uid != appUid) continue
            val runtime = reader.runtime(directory)
            if (runtime == null) {
                if (directory.exists()) unidentified = true
                continue
            }
            when (runtime) {
                RuntimeProcess.Proot -> proot = add(proot, reader.resident(directory))
                RuntimeProcess.Pi -> pi = add(pi, reader.resident(directory))
                RuntimeProcess.Other -> Unit
            }
        }
        MonitorSnapshot(
            app = app,
            proot = if (unidentified) RamReading.Unavailable else proot,
            pi = if (unidentified) RamReading.Unavailable else pi,
        )
    }

    private fun add(total: RamReading, reading: RamReading): RamReading = when {
        total == RamReading.Unavailable || reading == RamReading.Unavailable -> RamReading.Unavailable
        total is RamReading.Resident && reading is RamReading.Resident -> RamReading.Resident(total.kibibytes + reading.kibibytes)
        else -> reading
    }
}

private enum class RuntimeProcess { Proot, Pi, Other }

private class ProcReader(private val context: CoroutineContext) {
    private val buffer = ByteArray(512)
    private lateinit var input: FileInputStream
    private var position = 0
    private var limit = 0

    fun resident(directory: File): RamReading {
        val kibibytes = try {
            FileInputStream(File(directory, "status")).use {
                reset(it)
                readResident()
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        return kibibytes?.let(RamReading::Resident) ?: RamReading.Unavailable
    }

    fun runtime(directory: File): RuntimeProcess? = try {
        FileInputStream(File(directory, "cmdline")).use {
            reset(it)
            readRuntime()
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun reset(source: FileInputStream) {
        input = source
        position = 0
        limit = 0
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
        val proot = "libproot_exec.so"
        val node = "node"
        var prootMatched = 0
        var nodeMatched = 0
        while (true) {
            val byte = readByte()
            if (byte < 0) return RuntimeProcess.Other
            if (byte == 0) break
            if (byte == 47) {
                prootMatched = 0
                nodeMatched = 0
            } else {
                prootMatched = match(proot, prootMatched, byte)
                nodeMatched = match(node, nodeMatched, byte)
            }
        }
        if (prootMatched == proot.length) return RuntimeProcess.Proot
        if (nodeMatched != node.length) return RuntimeProcess.Other
        val worker = "/opt/mybot/worker.mjs"
        var matched = 0
        while (true) {
            val byte = readByte()
            if (byte < 0) return RuntimeProcess.Other
            if (byte == 0) {
                if (matched == worker.length) return RuntimeProcess.Pi
                matched = 0
            } else {
                matched = match(worker, matched, byte)
            }
        }
    }

    private fun match(expected: String, matched: Int, byte: Int): Int =
        if (matched in expected.indices && byte == expected[matched].code) matched + 1 else -1
}
