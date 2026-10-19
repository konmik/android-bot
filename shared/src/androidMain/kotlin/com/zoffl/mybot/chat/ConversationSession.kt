package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.runtime.promptCommand
import com.zoffl.mybot.runtime.receive
import com.zoffl.mybot.runtime.startAgentProcess
import com.zoffl.mybot.runtime.stopAgentProcess
import com.zoffl.mybot.runtime.SessionCommand
import com.zoffl.mybot.runtime.SessionEvent
import com.zoffl.mybot.serialization.appJson
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString

class ConversationSession(application: Application, directory: File? = null, sessionId: String? = null) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val processLock = Any()
    private val mutableState = MutableStateFlow(ChatState())
    val state = mutableState.asStateFlow()
    private val commandIds = AtomicLong()
    private val writerMutex = Mutex()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private val startup = CompletableDeferred<Unit>()
    private val stderr = StringBuilder()
    @Volatile private var closed = false

    init {
        scope.launch {
            try {
                val child = startAgentProcess(application, directory, sessionId)
                synchronized(processLock) {
                    if (closed) {
                        stopAgentProcess(child, null)
                        return@launch
                    }
                    process = child
                    writer = child.outputStream.bufferedWriter()
                }
                scope.launch {
                    try {
                        child.errorStream.bufferedReader().useLines { lines ->
                            lines.forEach { line -> synchronized(stderr) {
                                stderr.appendLine(line)
                                if (stderr.length > 4096) stderr.delete(0, stderr.length - 4096)
                            } }
                        }
                    } catch (error: java.io.IOException) {
                        if (!closed) fail(error.message ?: "Could not read from the session.")
                    }
                }
                scope.launch {
                    try {
                        child.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                if (line.isNotBlank()) {
                                    val event = appJson.decodeFromString<SessionEvent>(line)
                                    mutableState.update { it.receive(event) }
                                    if (event.type == "response" && event.command == "get_messages" && event.success) {
                                        mutableState.update { it.copy(phase = ChatPhase.Ready) }
                                        startup.complete(Unit)
                                    }
                                }
                            }
                        }
                        if (!closed) fail("The session stopped. " + synchronized(stderr) { stderr.toString().trim() })
                    } catch (error: Exception) {
                        if (!closed) fail(error.message ?: "Could not read from the session.")
                    }
                }
                command(SessionCommand(nextId(), "get_state"))
                command(SessionCommand(nextId(), "get_messages"))
                withTimeout(60_000) { startup.await() }
            } catch (error: Exception) {
                if (!closed) {
                    fail(error.message ?: "Could not start the session.")
                    synchronized(processLock) { process?.destroy() }
                }
            }
        }
    }

    fun send(prompt: String) {
        if (closed || prompt.isBlank() || mutableState.value.phase != ChatPhase.Ready) return
        mutableState.update { it.copy(phase = ChatPhase.Responding, error = null, activity = PiActivity.Working) }
        scope.launch {
            try {
                command(promptCommand(nextId(), prompt))
            } catch (error: Exception) {
                if (!closed) fail(error.message ?: "Could not send the prompt.")
            }
        }
    }

    private fun nextId() = "android-${commandIds.incrementAndGet()}"

    private suspend fun command(command: SessionCommand) = writerMutex.withLock {
        val output = checkNotNull(writer) { "The session is not running." }
        output.write(appJson.encodeToString(command))
        output.newLine()
        output.flush()
    }

    private fun fail(message: String) {
        mutableState.update { it.copy(phase = ChatPhase.Failed, error = message, activity = PiActivity.Idle) }
        startup.completeExceptionally(IllegalStateException(message))
    }

    fun close() {
        synchronized(processLock) {
            if (closed) return
            closed = true
            stopAgentProcess(process, writer)
            process = null
            writer = null
        }
        scope.cancel()
    }
}
