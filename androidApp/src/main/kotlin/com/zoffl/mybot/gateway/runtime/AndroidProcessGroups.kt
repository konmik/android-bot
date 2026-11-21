package com.zoffl.mybot.gateway.runtime

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class CommandOutput(val exitCode: Int, val output: String, val errors: String)

data class LinuxProcessId(val value: UUID)

interface LinuxProcessIO {
    fun start(id: LinuxProcessId, closeInput: Boolean): Result<Unit, String>
    suspend fun send(id: LinuxProcessId, text: String, closeInput: Boolean = false): Result<Unit, String>
    suspend fun nextLine(id: LinuxProcessId): Result<String?, String>
    suspend fun nextDiagnostic(id: LinuxProcessId): Result<String?, String>
    suspend fun awaitExit(id: LinuxProcessId): Result<Int, String>
    suspend fun collect(id: LinuxProcessId, outputLimit: Int): Result<CommandOutput, String>
    suspend fun release(id: LinuxProcessId): Result<Unit, String>
}

class AndroidProcessGroups(private val ioDispatcher: CoroutineDispatcher) : LinuxProcessIO {
    private val children = mutableMapOf<LinuxProcessId, Child>()

    private fun child(id: LinuxProcessId): Child? = synchronized(children) { children[id]?.takeUnless { it.stopping } }

    override fun start(id: LinuxProcessId, closeInput: Boolean): Result<Unit, String> =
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
        val child = synchronized(children) { children[id]?.also { it.stopping = true } }
            ?: return@withContext Result.Success(Unit)
        val result = child.release()
        if (result is Result.Success) synchronized(children) { children.remove(id, child) }
        result
    }

    suspend fun open(arguments: List<String>, environment: Map<String, String>, startImmediately: Boolean): Result<LinuxProcessId, String> {
        val id = LinuxProcessId(UUID.randomUUID())
        var pending: Child? = null
        try {
            val operation = withContext(ioDispatcher) {
                captureResult({ it.message ?: "Could not start the Linux process." }) {
                    val gate = "printf '%s\\n' \"\$\$\" && IFS= read -r start && [ \"\$start\" = run ] && exec \"\$@\""
                    val builder = ProcessBuilder(listOf("/system/bin/setsid", "/system/bin/sh", "-c", gate, "linux") + arguments)
                    builder.environment().apply { clear(); putAll(environment) }
                    val child = Child(builder.start(), ioDispatcher)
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
                pending?.release()?.getOrElse { cancelled.addSuppressed(IOException(it)) }
            }
            throw cancelled
        }
    }

    private class Child(private val process: Process, private val dispatcher: CoroutineDispatcher) {
        var stopping = false
        private var started = false
        private val job = SupervisorJob()
        private val io = CoroutineScope(job + dispatcher)
        private val output = process.inputStream.bufferedReader()
        private val errors = process.errorStream.reader()
        private val releaseLock = Mutex()
        private var group: Int? = null
        private var released = false

        suspend fun claim(): Result<Unit, String> {
            val identity = withTimeoutOrNull(5_000) { nextLine() } ?: return Result.Failure("Linux process startup timed out.")
            group = identity.getOrElse { return Result.Failure(it) }?.toIntOrNull()?.takeIf { it > 1 }
                ?: return Result.Failure("The Linux process did not establish its process group.")
            return Result.Success(Unit)
        }

        @Synchronized
        fun start(closeInput: Boolean): Result<Unit, String> {
            if (started) return Result.Failure("The Linux process has already started.")
            started = true
            return write("run\n", closeInput)
        }

        suspend fun send(text: String, closeInput: Boolean): Result<Unit, String> =
            io.async { write(text, closeInput) }.await()

        private fun write(text: String, closeInput: Boolean): Result<Unit, String> =
            captureResult({ it.message ?: "Could not write to the Linux process." }) {
                process.outputStream.write(text.toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                if (closeInput) process.outputStream.close()
            }

        suspend fun nextLine(): Result<String?, String> =
            io.async { captureResult({ it.message ?: "Could not read Linux output." }) { output.readLine() } }.await()

        suspend fun nextDiagnostic(): Result<String?, String> =
            io.async { captureResult({ it.message ?: "Could not read Linux diagnostics." }) {
                val buffer = CharArray(2048)
                val count = errors.read(buffer)
                if (count == -1) null else String(buffer, 0, count)
            } }.await()

        suspend fun awaitExit(): Result<Int, String> =
            io.async { captureResult({ it.message ?: "Could not await the Linux process." }) { process.waitFor() } }.await()

        suspend fun collect(outputLimit: Int): Result<CommandOutput, String> {
            val stdout = io.async { readCommandTail(output, outputLimit) }
            val stderr = io.async { readCommandTail(errors, 16384) }
            select {
                stdout.onAwait { it }
                stderr.onAwait { it }
            }.getOrElse { return Result.Failure(it) }
            val out = stdout.await().getOrElse { return Result.Failure(it) }
            val err = stderr.await().getOrElse { return Result.Failure(it) }
            val exit = awaitExit().getOrElse { return Result.Failure(it) }
            return Result.Success(CommandOutput(exit, out, err))
        }

        suspend fun release(): Result<Unit, String> = withContext(NonCancellable + dispatcher) {
            releaseLock.withLock {
                if (released) return@withLock Result.Success(Unit)
                captureResult({ it.message ?: "Could not release the Linux process." }) {
                    val id = group
                    if (id != null) signal(id, OsConstants.SIGTERM).getOrElse { return@withLock Result.Failure(it) }
                    else if (process.isAlive) process.destroy()
                    if (!awaitStopped(id, 500).getOrElse { return@withLock Result.Failure(it) }) {
                        if (id != null) signal(id, OsConstants.SIGKILL).getOrElse { return@withLock Result.Failure(it) }
                        if (process.isAlive) process.destroyForcibly()
                        if (!awaitStopped(id, 5_000).getOrElse { return@withLock Result.Failure(it) }) {
                            return@withLock Result.Failure("The Linux process group did not stop.")
                        }
                    }
                    group = null
                    val streams = listOf(process.outputStream, process.inputStream, process.errorStream)
                    var failure: IOException? = null
                    for (stream in streams) {
                        try { stream.close() } catch (error: IOException) { failure = error }
                    }
                    job.cancelAndJoin()
                    failure?.let { return@withLock Result.Failure(it.message ?: "Could not close the Linux process streams.") }
                    released = true
                }
            }
        }

        private suspend fun awaitStopped(id: Int?, timeout: Long): Result<Boolean, String> =
            withTimeoutOrNull(timeout) {
                while (process.isAlive || (id != null && signal(id, 0).getOrElse {
                        return@withTimeoutOrNull Result.Failure(it)
                    })) delay(20)
                Result.Success(true)
            } ?: Result.Success(false)

        private fun signal(id: Int, signal: Int): Result<Boolean, String> = try {
            Os.kill(-id, signal)
            Result.Success(true)
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.ESRCH) Result.Success(false)
            else Result.Failure(error.message ?: "Could not signal the Linux process group.")
        }
    }
}
