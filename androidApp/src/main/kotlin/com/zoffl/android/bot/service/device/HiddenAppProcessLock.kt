package com.zoffl.android.bot.service.device

import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

class HiddenAppProcessLock(private val ioDispatcher: CoroutineDispatcher) {
    private var processLockFile: RandomAccessFile? = null
    private var processLock: FileLock? = null
    private var processPidFile: File? = null

    suspend fun acquire(callbackMode: Boolean): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        val userId = Process.myUid() / 100000
        val lockPath = "/data/local/tmp/com.zoffl.android.bot-device-control-$userId.lock"
        val pidFile = File("/data/local/tmp/com.zoffl.android.bot-device-control-$userId.pid")
        processPidFile = pidFile
        val file = runInterruptible(ioDispatcher) {
            RandomAccessFile(lockPath, "rw").also { processLockFile = it }
        }
        Os.chmod(lockPath, 384)
        waitForProcessLock(file, pidFile, callbackMode).handleFailure { return@withContext Result.Failure(it) }
        writeProcessPid(pidFile)
        Result.Success(Unit)
    }

    fun release() {
        val pidFile = processPidFile
        processPidFile = null
        if (pidFile != null) removeOwnPidFile(pidFile)
        releaseFileLock()
        closeLockFile()
    }

    private suspend fun waitForProcessLock(
        file: RandomAccessFile,
        pidFile: File,
        callbackMode: Boolean,
    ): Result<Unit, DeviceError> {
        var waitedMs = 0L
        while (shouldRetryProcessLock(file, pidFile, callbackMode, waitedMs)) {
            delay(25.milliseconds)
            waitedMs += 25L
        }
        return processLockWaitResult()
    }

    private fun shouldRetryProcessLock(
        file: RandomAccessFile,
        pidFile: File,
        callbackMode: Boolean,
        waitedMs: Long,
    ): Boolean {
        val acquired = file.channel.tryLock()
        if (acquired != null) {
            processLock = acquired
            return false
        }
        return continueWaitingForProcessLock(callbackMode, pidFile, waitedMs)
    }

    private fun continueWaitingForProcessLock(
        callbackMode: Boolean,
        pidFile: File,
        waitedMs: Long,
    ): Boolean {
        maybeSignalStaleHelper(callbackMode, pidFile, waitedMs)
        return waitedMs < 5_000L
    }

    private fun maybeSignalStaleHelper(callbackMode: Boolean, pidFile: File, waitedMs: Long) {
        if (callbackMode) signalStaleHelper(pidFile, waitedMs)
    }

    private fun processLockWaitResult(): Result<Unit, DeviceError> =
        if (processLock != null) {
            Result.Success(Unit)
        } else {
            Result.Failure(DeviceError("adb_failed", "The previous Android debugging helper has not stopped."))
        }

    private fun signalStaleHelper(pidFile: File, waitedMs: Long) {
        val signal = STALE_HELPER_SIGNALS[waitedMs] ?: return
        signalPreviousHelper(pidFile, signal)
    }

    private fun writeProcessPid(pidFile: File) {
        captureResult("Write helper pid.") {
            pidFile.writeText(Process.myPid().toString())
            Os.chmod(pidFile.absolutePath, 384)
        }.handleFailure { }
    }

    private fun signalPreviousHelper(pidFile: File, signal: Int) {
        captureResult("Signal previous helper.") {
            val pid = readPreviousHelperPid(pidFile)
            if (pid != null) killHelperIfRunning(pid, signal)
        }.handleFailure { }
    }

    private fun killHelperIfRunning(pid: Int, signal: Int) {
        if (isHelperProcess(pid)) Os.kill(pid, signal)
    }

    private fun readPreviousHelperPid(pidFile: File): Int? {
        if (!pidFile.exists()) return null
        return parseSignalablePid(pidFile.readText().trim())
    }

    private fun parseSignalablePid(rawPid: String): Int? {
        val pid = rawPid.toIntOrNull() ?: return null
        return signalablePidOrNull(pid)
    }

    private fun signalablePidOrNull(pid: Int): Int? =
        if (isSignalablePid(pid)) pid else null

    private fun isSignalablePid(pid: Int): Boolean =
        (pid > 1) and isOtherProcessPid(pid)

    private fun isOtherProcessPid(pid: Int): Boolean = pid != Process.myPid()

    private fun isHelperProcess(pid: Int): Boolean {
        val cmdlineFile = File("/proc/$pid/cmdline")
        return when {
            cmdlineFile.exists() -> cmdlineFile.readText().contains("HiddenAppServer")
            else -> false
        }
    }

    private fun removeOwnPidFile(pidFile: File) {
        captureResult("Remove helper pid.") {
            if (pidFile.exists()) deletePidFileIfOwn(pidFile)
        }.handleFailure { }
    }

    private fun deletePidFileIfOwn(pidFile: File) {
        if (pidFile.readText().trim() == Process.myPid().toString()) {
            pidFile.delete()
        }
    }

    private fun releaseFileLock() {
        val lock = processLock ?: return
        processLock = null
        captureResult("Release lock.") { releaseValidFileLock(lock) }
    }

    private fun releaseValidFileLock(lock: FileLock) {
        if (lock.isValid) lock.release()
    }

    private fun closeLockFile() {
        val file = processLockFile ?: return
        processLockFile = null
        captureResult("Close lock file.") { file.close() }
    }

    private companion object {
        val STALE_HELPER_SIGNALS = mapOf(
            500L to OsConstants.SIGTERM,
            2_500L to OsConstants.SIGKILL,
        )
    }
}
