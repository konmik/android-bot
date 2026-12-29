package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.util.AppDispatchers
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class CommandOutput(val exitCode: Int, val output: String, val errors: String)

data class LinuxProcessId(val value: UUID)

interface LinuxProcessIO {
    suspend fun start(id: LinuxProcessId, closeInput: Boolean): Result<Unit, String>
    suspend fun send(id: LinuxProcessId, text: String, closeInput: Boolean = false): Result<Unit, String>
    suspend fun nextLine(id: LinuxProcessId): Result<String?, String>
    suspend fun nextDiagnostic(id: LinuxProcessId): Result<String?, String>
    suspend fun awaitExit(id: LinuxProcessId): Result<Int, String>
    suspend fun collect(id: LinuxProcessId, outputLimit: Int): Result<CommandOutput, String>
    suspend fun release(id: LinuxProcessId): Result<Unit, String>
}

class AndroidProcessGroups(private val dispatchers: AppDispatchers) : LinuxProcessIO {
    private val children = mutableMapOf<LinuxProcessId, Child>()

    private fun child(id: LinuxProcessId): Child? = synchronized(children) { children[id]?.takeUnless { it.stopping } }

    override suspend fun start(id: LinuxProcessId, closeInput: Boolean): Result<Unit, String> =
        child(id)?.start(closeInput) ?: Result.Failure("The Linux process is closed.")

    override suspend fun send(id: LinuxProcessId, text: String, closeInput: Boolean): Result<Unit, String> =
        child(id)?.send(text, closeInput) ?: Result.Failure("The Linux process is closed.")

    override suspend fun nextLine(id: LinuxProcessId): Result<String?, String> =
        child(id)?.nextLine() ?: Result.Failure("The Linux process is closed.")

    override suspend fun nextDiagnostic(id: LinuxProcessId): Result<String?, String> =
        child(id)?.nextDiagnostic() ?: Result.Failure("The Linux process is closed.")

    override suspend fun awaitExit(id: LinuxProcessId): Result<Int, String> =
        child(id)?.awaitExit() ?: Result.Failure("The Linux process is closed.")

    override suspend fun collect(id: LinuxProcessId, outputLimit: Int): Result<CommandOutput, String> =
        child(id)?.collect(outputLimit) ?: Result.Failure("The Linux process is closed.")

    override suspend fun release(id: LinuxProcessId): Result<Unit, String> = withContext(NonCancellable) {
        releaseChild(id)
    }

    private suspend fun releaseChild(id: LinuxProcessId): Result<Unit, String> {
        val child = takeChildForRelease(id) ?: return Result.Success(Unit)
        val result = child.release()
        removeReleasedChild(id, child, result)
        return result
    }

    private fun takeChildForRelease(id: LinuxProcessId): Child? =
        synchronized(children) { children[id]?.also { it.stopping = true } }

    private fun removeReleasedChild(id: LinuxProcessId, child: Child, result: Result<Unit, String>) {
        if (result is Result.Success) synchronized(children) { children.remove(id, child) }
    }

    suspend fun open(arguments: List<String>, environment: Map<String, String>, startImmediately: Boolean): Result<LinuxProcessId, String> {
        val id = LinuxProcessId(UUID.randomUUID())
        var pending: Child? = null
        try {
            val operation = withContext(dispatchers.io) {
                captureResult({ it.message ?: "Could not start the Linux process." }) {
                    val gate = $$"printf '%s\\n' \"$$\" && IFS= read -r start && [ \"$start\" = run ] && exec \"$@\""
                    val builder = ProcessBuilder(listOf("/system/bin/setsid", "/system/bin/sh", "-c", gate, "linux") + arguments)
                    builder.environment().apply { clear(); putAll(environment) }
                    val child = Child(builder.start(), dispatchers.io)
                    pending = child
                    child.claim().getOrElse { return@withContext Result.Failure(it) }
                    if (startImmediately) child.start(closeInput = false).getOrElse { return@withContext Result.Failure(it) }
                    child
                }
            }
            val child = operation.getOrElse { error ->
                pending?.release()?.getOrElse { return Result.Failure("$error $it") }
                return Result.Failure(error)
            }
            synchronized(children) { children[id] = child }
            return Result.Success(id)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                releasePendingOnCancel(pending, cancelled)
            }
            throw cancelled
        }
    }

    private suspend fun releasePendingOnCancel(pending: Child?, cancelled: CancellationException) {
        if (pending != null) suppressReleaseFailure(pending.release(), cancelled)
    }

    private fun suppressReleaseFailure(result: Result<Unit, String>, cancelled: CancellationException) {
        if (result is Result.Failure) cancelled.addSuppressed(IOException(result.error))
    }

    private class Child(private val process: Process, private val dispatcher: CoroutineDispatcher) {
        var stopping = false
        private var started = false
        private val io = CoroutineScope(SupervisorJob() + dispatcher)
        private val writeLock = Mutex()
        private val output = process.inputStream.bufferedReader()
        private val errors = process.errorStream.reader()
        private val releaseLock = Mutex()
        private var group: Int? = null
        private var released = false

        private class FailureTracker(var first: String? = null)

        suspend fun claim(): Result<Unit, String> {
            val identity = withTimeoutOrNull(5.seconds) { nextLine() }
                ?: return Result.Failure("Linux process startup timed out.")
            val parsed = parseClaimedGroup(identity)
            if (parsed is Result.Failure) return parsed
            group = (parsed as Result.Success).value
            return Result.Success(Unit)
        }

        private fun parseClaimedGroup(identity: Result<String?, String>): Result<Int, String> {
            if (identity is Result.Failure) return identity
            val id = parseProcessGroupId((identity as Result.Success).value)
                ?: return Result.Failure("The Linux process did not establish its process group.")
            return Result.Success(id)
        }

        private fun parseProcessGroupId(line: String?): Int? {
            val id = line?.toIntOrNull() ?: return null
            return if (id > 1) id else null
        }

        suspend fun start(closeInput: Boolean): Result<Unit, String> = withContext(dispatcher) {
            writeLock.withLock {
                if (started) return@withLock Result.Failure("The Linux process has already started.")
                started = true
                write("run\n", closeInput)
            }
        }

        suspend fun send(text: String, closeInput: Boolean): Result<Unit, String> = withContext(dispatcher) {
            writeLock.withLock { write(text, closeInput) }
        }

        private fun write(text: String, closeInput: Boolean): Result<Unit, String> =
            captureResult({ it.message ?: "Could not write to the Linux process." }) {
                process.outputStream.write(text.toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                if (closeInput) process.outputStream.close()
            }

        suspend fun nextLine(): Result<String?, String> = withContext(dispatcher) {
            captureResult({ it.message ?: "Could not read Linux output." }) { output.readLine() }
        }

        suspend fun nextDiagnostic(): Result<String?, String> = withContext(dispatcher) {
            captureResult({ it.message ?: "Could not read Linux diagnostics." }) {
                val buffer = CharArray(2048)
                val count = errors.read(buffer)
                if (count == -1) null else String(buffer, 0, count)
            }
        }

        suspend fun awaitExit(): Result<Int, String> = withContext(dispatcher) {
            captureResult({ it.message ?: "Could not await the Linux process." }) { process.waitFor() }
        }

        suspend fun collect(outputLimit: Int): Result<CommandOutput, String> {
            val results = Channel<Pair<Boolean, Result<String, String>>>(2)
            val stdout = io.launch { results.trySend(true to readCommandTail(output, outputLimit, dispatcher)) }
            val stderr = io.launch { results.trySend(false to readCommandTail(errors, 16384, dispatcher)) }
            return try {
                awaitCollectedOutput(results)
            } finally {
                stdout.cancel()
                stderr.cancel()
                results.close()
            }
        }

        private suspend fun awaitCollectedOutput(
            results: Channel<Pair<Boolean, Result<String, String>>>,
        ): Result<CommandOutput, String> = when (val streams = receiveStreams(results)) {
            is Result.Failure -> streams
            is Result.Success -> finishCommandOutput(streams.value.first, streams.value.second)
        }

        private suspend fun receiveStreams(
            results: Channel<Pair<Boolean, Result<String, String>>>,
        ): Result<Pair<String, String>, String> {
            val first = results.receive()
            val firstResult = first.second
            if (firstResult is Result.Failure) return firstResult
            val second = results.receive()
            return pairStreamValues(first.first, (firstResult as Result.Success).value, second.second)
        }

        private fun pairStreamValues(
            firstIsOut: Boolean,
            firstValue: String,
            secondResult: Result<String, String>,
        ): Result<Pair<String, String>, String> {
            if (secondResult is Result.Failure) return secondResult
            val secondValue = (secondResult as Result.Success).value
            return Result.Success(if (firstIsOut) firstValue to secondValue else secondValue to firstValue)
        }

        private suspend fun finishCommandOutput(out: String, err: String): Result<CommandOutput, String> =
            when (val exit = awaitExit()) {
                is Result.Failure -> exit
                is Result.Success -> Result.Success(CommandOutput(exit.value, out, err))
            }

        suspend fun release(): Result<Unit, String> = withContext(NonCancellable + dispatcher) {
            releaseLocked()
        }

        private suspend fun releaseLocked(): Result<Unit, String> = releaseLock.withLock {
            performReleaseLocked()
        }

        private suspend fun performReleaseLocked(): Result<Unit, String> {
            if (released) return Result.Success(Unit)
            val tracker = FailureTracker()
            stopProcessAndGroup(tracker)
            closeProcessStreams(tracker)
            io.cancel()
            return finishReleaseState(tracker)
        }

        private fun finishReleaseState(tracker: FailureTracker): Result<Unit, String> {
            val error = tracker.first
            if (error != null) return Result.Failure(error)
            released = true
            return Result.Success(Unit)
        }

        private suspend fun stopProcessAndGroup(tracker: FailureTracker) {
            val result = captureResult(::releaseProcessError) { terminateGroupAndProcess(tracker) }
            recordResultFailure(tracker, result)
        }

        private fun releaseProcessError(error: Exception): String =
            error.message ?: "Could not release the Linux process."

        private suspend fun terminateGroupAndProcess(tracker: FailureTracker) {
            val id = group
            sendTermSignal(id, tracker)
            val stopped = awaitStopped(id, 500.milliseconds)
            recordResultFailure(tracker, stopped)
            if (!isConfirmedStopped(stopped)) forceKillGroupAndProcess(id, tracker)
            if (tracker.first == null) group = null
        }

        private fun sendTermSignal(id: Int?, tracker: FailureTracker) {
            if (id != null) {
                recordResultFailure(tracker, signal(id, OsConstants.SIGTERM))
            } else if (process.isAlive) {
                process.destroy()
            }
        }

        private suspend fun forceKillGroupAndProcess(id: Int?, tracker: FailureTracker) {
            if (id != null) recordResultFailure(tracker, signal(id, OsConstants.SIGKILL))
            if (process.isAlive) process.destroyForcibly()
            recordKillOutcome(awaitStopped(id, 5.seconds), tracker)
        }

        private fun recordKillOutcome(killed: Result<Boolean, String>, tracker: FailureTracker) {
            if (killed is Result.Failure) {
                recordFailure(tracker, killed.error)
            } else if (!isConfirmedStopped(killed)) {
                recordFailure(tracker, "The Linux process group did not stop.")
            }
        }

        private fun isConfirmedStopped(result: Result<Boolean, String>): Boolean =
            result is Result.Success && result.value

        private fun closeProcessStreams(tracker: FailureTracker) {
            for (stream in listOf(process.outputStream, process.inputStream, process.errorStream)) {
                closeStream(stream, tracker)
            }
        }

        private fun closeStream(stream: Closeable, tracker: FailureTracker) {
            try {
                stream.close()
            } catch (error: IOException) {
                recordFailure(tracker, error.message ?: "Could not close the Linux process streams.")
            }
        }

        private fun recordResultFailure(tracker: FailureTracker, result: Result<*, String>) {
            if (result is Result.Failure) recordFailure(tracker, result.error)
        }

        private fun recordFailure(tracker: FailureTracker, message: String) {
            if (tracker.first == null) tracker.first = message
        }

        private suspend fun awaitStopped(id: Int?, timeout: Duration): Result<Boolean, String> =
            withTimeoutOrNull(timeout) { pollUntilStopped(id) } ?: Result.Success(false)

        private suspend fun pollUntilStopped(id: Int?): Result<Boolean, String> {
            while (true) {
                stopCheckResult(id)?.let { return it }
                delay(20.milliseconds)
            }
        }

        private fun stopCheckResult(id: Int?): Result<Boolean, String>? {
            if (process.isAlive) return null
            if (id == null) return Result.Success(true)
            return checkGroupSignal(id)
        }

        private fun checkGroupSignal(id: Int): Result<Boolean, String>? = when (val active = signal(id, 0)) {
            is Result.Failure -> active
            is Result.Success -> if (active.value) null else Result.Success(true)
        }

        private fun signal(id: Int, signal: Int): Result<Boolean, String> = try {
            Os.kill(-id, signal)
            Result.Success(true)
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.ESRCH) Result.Success(false)
            else Result.Failure(error.message ?: "Could not signal the Linux process group.")
        }
    }
}
