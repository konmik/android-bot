package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.util.Result
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

suspend fun openAgentHostProcess(
    processes: LinuxProcesses,
    onCancelled: () -> Unit,
): Result<LinuxProcessId, String> = try {
    withTimeoutOrNull(30.seconds) { processes.openHost() } ?: Result.Failure("Could not start the agent host.")
} catch (cancelled: CancellationException) {
    onCancelled()
    throw cancelled
} catch (error: Exception) {
    Result.Failure(error.message ?: "Could not start the agent host.")
}

fun startAgentHostPumps(
    scope: CoroutineScope,
    process: LinuxProcessId,
    commands: Channel<String>,
    processes: LinuxProcesses,
    onDequeue: () -> Unit,
    onDiagnostic: (String) -> Unit,
    onFrame: (HostEventFrame, String) -> Unit,
    onStop: (String?) -> Unit,
    onEventExit: (String?) -> Unit,
) {
    scope.launch { runCommandPump(process, commands, processes, onDequeue, onStop) }
    scope.launch { runDiagnosticPump(process, processes, onDiagnostic, onStop) }
    scope.launch { runEventPump(process, processes, onFrame, onEventExit) }
}

private suspend fun runCommandPump(
    process: LinuxProcessId,
    commands: Channel<String>,
    processes: LinuxProcesses,
    onDequeue: () -> Unit,
    onStop: (String?) -> Unit,
) {
    var reason: String? = null
    try {
        reason = pumpCommands(process, commands, processes, onDequeue)
    } finally {
        onStop(reason)
    }
}

private suspend fun pumpCommands(
    process: LinuxProcessId,
    commands: Channel<String>,
    processes: LinuxProcesses,
    onDequeue: () -> Unit,
): String? {
    for (command in commands) {
        onDequeue()
        val sent = processes.send(process, command + "\n")
        if (sent is Result.Failure) return sent.error
    }
    return null
}

private suspend fun runDiagnosticPump(
    process: LinuxProcessId,
    processes: LinuxProcesses,
    onDiagnostic: (String) -> Unit,
    onStop: (String?) -> Unit,
) {
    var reason: String? = null
    try {
        reason = pumpDiagnostics(process, processes, onDiagnostic)
    } finally {
        onStop(reason)
    }
}

private suspend fun pumpDiagnostics(
    process: LinuxProcessId,
    processes: LinuxProcesses,
    onDiagnostic: (String) -> Unit,
): String? {
    while (true) {
        val result = processes.nextDiagnostic(process)
        if (result is Result.Failure) return result.error
        val chunk = (result as Result.Success).value ?: return null
        onDiagnostic(chunk)
    }
}

private suspend fun runEventPump(
    process: LinuxProcessId,
    processes: LinuxProcesses,
    onFrame: (HostEventFrame, String) -> Unit,
    onEventExit: (String?) -> Unit,
) {
    var reason: String? = null
    try {
        reason = pumpEvents(process, processes, onFrame)
    } finally {
        onEventExit(reason)
    }
}

private suspend fun pumpEvents(
    process: LinuxProcessId,
    processes: LinuxProcesses,
    onFrame: (HostEventFrame, String) -> Unit,
): String {
    while (true) {
        val lineResult = processes.nextLine(process)
        if (lineResult is Result.Failure) return lineResult.error
        val line = (lineResult as Result.Success).value ?: return "The agent host stopped."
        val error = dispatchEventLine(line, onFrame)
        if (error != null) return error
    }
}

private fun dispatchEventLine(line: String, onFrame: (HostEventFrame, String) -> Unit): String? {
    val frameResult = decodeHostEventFrame(line)
    if (frameResult is Result.Failure) return frameResult.error
    onFrame((frameResult as Result.Success).value, line)
    return null
}

fun streamHostSessionEvents(
    events: Channel<String>,
    onFinished: () -> String?,
): Flow<Result<String, String>> = flow {
    for (event in events) emit(Result.Success(event))
    val err = onFinished()
    if (err != null) emit(Result.Failure(err))
}

suspend fun runAgentRetentionRecovery(
    shouldContinue: () -> Boolean,
    recover: suspend () -> Result<Unit, String>,
) {
    var backoff = 1.seconds
    while (true) {
        delay(backoff)
        if (!shouldContinue()) return
        if (recover() is Result.Success) return
        backoff = nextRecoveryBackoff(backoff)
    }
}

private fun nextRecoveryBackoff(backoff: Duration): Duration = (backoff * 2).coerceAtMost(30.seconds)

sealed interface HostOpenBooking<out S> {
    data class Admitted(val key: HostSessionKey) : HostOpenBooking<Nothing>
    data class Waiting<S>(val session: S) : HostOpenBooking<S>
}

sealed interface HostAdmitStep<out T, out H> {
    data class Booked<T>(val result: Result<T, String>) : HostAdmitStep<T, Nothing>
    sealed interface Wait<out H> : HostAdmitStep<Nothing, H>
    data class WaitHost<H>(val host: H) : Wait<H>
    data class WaitStartup(val startId: Long, val shouldLaunch: Boolean) : Wait<Nothing>
}

suspend fun <S> runHostOpenLoop(
    tryBook: suspend () -> Result<HostOpenBooking<S>, String>,
    awaitPrevious: suspend (S) -> Result<HostSessionKey, String>?,
): Result<HostSessionKey, String> {
    while (true) {
        val booking = tryBook()
        if (booking is Result.Failure) return booking
        val outcome = resolveHostOpenBooking((booking as Result.Success).value, awaitPrevious)
        if (outcome != null) return outcome
    }
}

private suspend fun <S> resolveHostOpenBooking(
    booking: HostOpenBooking<S>,
    awaitPrevious: suspend (S) -> Result<HostSessionKey, String>?,
): Result<HostSessionKey, String>? = when (booking) {
    is HostOpenBooking.Admitted -> Result.Success(booking.key)
    is HostOpenBooking.Waiting -> awaitPrevious(booking.session)
}

suspend fun <T, H> runHostAdmissionLoop(
    nextStep: () -> HostAdmitStep<T, H>,
    awaitHostStopped: suspend (H) -> Result.Failure<String>?,
    awaitStartup: suspend (Long, Boolean) -> Result.Failure<String>?,
): Result<T, String> {
    while (true) {
        when (val step = nextStep()) {
            is HostAdmitStep.Booked -> return step.result
            is HostAdmitStep.Wait -> {
                val failure = awaitHostAdmitWait(step, awaitHostStopped, awaitStartup)
                if (failure != null) return failure
            }
        }
    }
}

private suspend fun <H> awaitHostAdmitWait(
    step: HostAdmitStep.Wait<H>,
    awaitHostStopped: suspend (H) -> Result.Failure<String>?,
    awaitStartup: suspend (Long, Boolean) -> Result.Failure<String>?,
): Result.Failure<String>? = when (step) {
    is HostAdmitStep.WaitHost -> awaitHostStopped(step.host)
    is HostAdmitStep.WaitStartup -> awaitStartup(step.startId, step.shouldLaunch)
}
