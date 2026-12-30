package com.zoffl.android.bot.gateway.device

import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.closeQuietly
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.runQuietly
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class HiddenAppProcessLock(private val dispatchers: AppDispatchers) {
    private class AcquiredProcessLock(
        val file: RandomAccessFile,
        val lock: FileLock,
        val pidFile: File,
    )

    private val mutex = Mutex()
    private var activeLock: AcquiredProcessLock? = null

    suspend fun acquire(
        replaceExisting: Boolean,
        lockDirectory: File = File(DEFAULT_LOCK_DIR),
    ): Result<Unit, DeviceError> = mutex.withLock {
        withContext(dispatchers.io) {
            releaseLocked()
            acquireLocked(replaceExisting, lockDirectory)
        }
    }

    suspend fun release() = mutex.withLock {
        withContext(NonCancellable + dispatchers.io) {
            releaseLocked()
        }
    }

    private suspend fun acquireLocked(
        replaceExisting: Boolean,
        lockDirectory: File,
    ): Result<Unit, DeviceError> {
        val userId = Process.myUid() / 100000
        val lockFile = File(lockDirectory, "com.zoffl.android.bot-device-control-$userId.lock")
        val pidFile = File(lockDirectory, "com.zoffl.android.bot-device-control-$userId.pid")
        return try {
            openAndCommitLock(lockFile, pidFile, replaceExisting)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            Result.Failure(DeviceError("adb_failed", lockErrorMessage(error)))
        }
    }

    private suspend fun openAndCommitLock(
        lockFile: File,
        pidFile: File,
        replaceExisting: Boolean,
    ): Result<Unit, DeviceError> {
        currentCoroutineContext().ensureActive()
        val opened = runInterruptible(dispatchers.io) { RandomAccessFile(lockFile, "rw") }
        var lock: FileLock? = null
        var committed = false
        return try {
            Os.chmod(lockFile.absolutePath, 384)
            val acquired = waitForProcessLock(opened, pidFile, replaceExisting).getOrElse {
                return Result.Failure(it)
            }
            lock = acquired
            commitLock(opened, acquired, pidFile)
            committed = true
            Result.Success(Unit)
        } finally {
            releaseIfUncommitted(committed, lock, opened)
        }
    }

    private suspend fun commitLock(opened: RandomAccessFile, lock: FileLock, pidFile: File) {
        currentCoroutineContext().ensureActive()
        writeProcessPid(pidFile)
        activeLock = AcquiredProcessLock(opened, lock, pidFile)
    }

    private fun releaseIfUncommitted(committed: Boolean, lock: FileLock?, file: RandomAccessFile?) {
        if (!committed) releaseFileLock(lock, file)
    }

    private fun lockErrorMessage(error: Exception): String =
        error.message ?: "Could not acquire helper process lock."

    private suspend fun waitForProcessLock(
        file: RandomAccessFile,
        pidFile: File,
        replaceExisting: Boolean,
    ): Result<FileLock, DeviceError> {
        var waitedMs = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val attempt = attemptProcessLock(file, pidFile, replaceExisting, waitedMs)
            if (attempt != null) return attempt
            delay(25.milliseconds)
            waitedMs += 25L
        }
    }

    private fun attemptProcessLock(
        file: RandomAccessFile,
        pidFile: File,
        replaceExisting: Boolean,
        waitedMs: Long,
    ): Result<FileLock, DeviceError>? {
        val acquired = tryLockFile(file)
        if (acquired != null) return Result.Success(acquired)
        signalStaleHelperIfReplacing(replaceExisting, pidFile, waitedMs)
        return lockTimeoutFailure(waitedMs)
    }

    private fun signalStaleHelperIfReplacing(replaceExisting: Boolean, pidFile: File, waitedMs: Long) {
        if (replaceExisting) signalStaleHelper(pidFile, waitedMs)
    }

    private fun lockTimeoutFailure(waitedMs: Long): Result<FileLock, DeviceError>? =
        if (waitedMs >= 5_000L) {
            Result.Failure(DeviceError("adb_failed", "The previous Android debugging helper has not stopped."))
        } else {
            null
        }

    private fun tryLockFile(file: RandomAccessFile): FileLock? =
        captureResult("Try lock.") { file.channel.tryLock() }.getOrElse { null }

    private fun signalStaleHelper(pidFile: File, waitedMs: Long) {
        val signal = STALE_HELPER_SIGNALS[waitedMs] ?: return
        signalPreviousHelper(pidFile, signal)
    }

    private fun writeProcessPid(pidFile: File) = runQuietly {
        pidFile.writeText(Process.myPid().toString())
        Os.chmod(pidFile.absolutePath, 384)
    }

    private fun signalPreviousHelper(pidFile: File, signal: Int) = runQuietly {
        val pid = readPreviousHelperPid(pidFile)
        if (pid != null) killHelperIfRunning(pid, signal)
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
        return validSignalablePid(pid)
    }

    private fun validSignalablePid(pid: Int): Int? =
        if (isSignalablePid(pid)) pid else null

    private fun isSignalablePid(pid: Int): Boolean =
        isPositivePid(pid) and isOtherProcess(pid)

    private fun isPositivePid(pid: Int): Boolean = pid > 1

    private fun isOtherProcess(pid: Int): Boolean = pid != Process.myPid()

    private fun isHelperProcess(pid: Int): Boolean {
        val cmdline = readProcessCmdline(pid) ?: return false
        return cmdline.contains("HiddenAppServer")
    }

    private fun readProcessCmdline(pid: Int): String? {
        val cmdlineFile = File("/proc/$pid/cmdline")
        return if (cmdlineFile.exists()) cmdlineFile.readText() else null
    }

    private fun releaseLocked() {
        val current = activeLock ?: return
        activeLock = null
        removeOwnPidFile(current.pidFile)
        releaseFileLock(current.lock, current.file)
    }

    private fun releaseFileLock(lock: FileLock?, file: RandomAccessFile?) {
        lock?.let { runQuietly { if (it.isValid) it.release() } }
        file?.closeQuietly()
    }

    private fun removeOwnPidFile(pidFile: File) = runQuietly {
        if (pidFile.exists()) deletePidFileIfOwn(pidFile)
    }

    private fun deletePidFileIfOwn(pidFile: File) {
        if (pidFile.readText().trim() == Process.myPid().toString()) {
            pidFile.delete()
        }
    }

    private companion object {
        const val DEFAULT_LOCK_DIR = "/data/local/tmp"
        val STALE_HELPER_SIGNALS = mapOf(
            500L to OsConstants.SIGTERM,
            2_500L to OsConstants.SIGKILL,
        )
    }
}
