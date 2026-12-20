package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.util.AppDispatchers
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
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
            val operation = withContext(dispatchers.io) {
                captureResult({ it.message ?: "Could not start the Linux process." }) {
                    val gate = "printf '%s\\n' \"\$\$\" && IFS= read -r start && [ \"\$start\" = run ] && exec \"\$@\""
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
                pending?.release()?.getOrElse { cancelled.addSuppressed(IOException(it)) }
            }
            throw cancelled
        }
    }

    private class Child(private val process: Process, private val dispatcher: CoroutineDispatcher) {
        var stopping = false
        private var started = false
        private val writeLock = Mutex()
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

        suspend fun collect(outputLimit: Int): Result<CommandOutput, String> = coroutineScope {
            val results = Channel<Pair<Boolean, Result<String, String>>>(2)
            val stdout = launch(dispatcher) { results.send(true to readCommandTail(output, outputLimit, dispatcher)) }
            val stderr = launch(dispatcher) { results.send(false to readCommandTail(errors, 16384, dispatcher)) }
            try {
                var out: String? = null
                var err: String? = null
                repeat(2) {
                    val (isOut, result) = results.receive()
                    val value = result.getOrElse { return@coroutineScope Result.Failure(it) }
                    if (isOut) out = value else err = value
                }
                val exit = awaitExit().getOrElse { return@coroutineScope Result.Failure(it) }
                Result.Success(CommandOutput(exit, out.orEmpty(), err.orEmpty()))
            } finally {
                stdout.cancel()
                stderr.cancel()
                results.close()
            }
        }

        suspend fun release(): Result<Unit, String> = withContext(NonCancellable + dispatcher) {
            releaseLock.withLock {
                if (released) return@withLock Result.Success(Unit)
                var firstFailure: String? = null
                fun record(message: String) { if (firstFailure == null) firstFailure = message }
                captureResult({ it.message ?: "Could not release the Linux process." }) {
                    val id = group
                    if (id != null) {
                        val term = signal(id, OsConstants.SIGTERM)
                        if (term is Result.Failure) record(term.error)
                    } else if (process.isAlive) process.destroy()
                    val stopped = awaitStopped(id, 500)
                    if (stopped is Result.Failure) record(stopped.error)
                    if (stopped !is Result.Success || !stopped.value) {
                        if (id != null) {
                            val kill = signal(id, OsConstants.SIGKILL)
                            if (kill is Result.Failure) record(kill.error)
                        }
                        if (process.isAlive) process.destroyForcibly()
                        val killed = awaitStopped(id, 5_000)
                        if (killed is Result.Failure) record(killed.error)
                        else if (killed is Result.Success && !killed.value) record("The Linux process group did not stop.")
                    }
                    if (firstFailure == null) group = null
                }.let { if (it is Result.Failure) record(it.error) }
                for (stream in listOf(process.outputStream, process.inputStream, process.errorStream)) {
                    try { stream.close() } catch (error: IOException) { record(error.message ?: "Could not close the Linux process streams.") }
                }
                if (firstFailure == null) released = true
                firstFailure?.let { Result.Failure(it) } ?: Result.Success(Unit)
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
