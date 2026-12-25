package com.zoffl.android.bot.gateway.monitor

import android.system.Os
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private enum class RuntimeProcess { Pi, Other }

private class RamAccumulator(
    var other: RamReading = RamReading.Stopped,
    var pi: RamReading = RamReading.Stopped,
    var unidentified: Boolean = false,
)

suspend fun readProcRam(proc: File, appPid: Int, appUid: Int): MonitorSnapshot {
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

private fun addRam(total: RamReading, reading: RamReading): RamReading = when {
    total == RamReading.Unavailable || reading == RamReading.Unavailable -> RamReading.Unavailable
    total is RamReading.Resident && reading is RamReading.Resident -> RamReading.Resident(total.kibibytes + reading.kibibytes)
    else -> reading
}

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
        val host = "/opt/com.zoffl.android.bot/host.mjs"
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
