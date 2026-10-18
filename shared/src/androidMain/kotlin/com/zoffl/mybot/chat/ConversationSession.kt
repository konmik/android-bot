package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.runtime.promptCommand
import com.zoffl.mybot.runtime.receive
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.runtime.TermuxConnectionSettings
import com.zoffl.mybot.runtime.openAgentConnection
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

class ConversationSession internal constructor(
    application: Application,
    directory: File?,
    sessionId: String?,
    termux: TermuxConnectionSettings?,
) {
    constructor(application: Application, directory: File? = null, sessionId: String? = null) :
        this(application, directory, sessionId, null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionLock = Any()
    private val mutableState = MutableStateFlow(ChatState())
    val state = mutableState.asStateFlow()
    private val commandIds = AtomicLong()
    private val writerMutex = Mutex()
    private var connection: AgentConnection? = null
    private var writer: BufferedWriter? = null
    private val startup = CompletableDeferred<Unit>()
    private val stderr = StringBuilder()
    @Volatile private var closed = false

    init {
        scope.launch {
            try {
                val opened = openAgentConnection(application, directory, sessionId, termux)
                synchronized(connectionLock) {
                    if (closed) {
                        opened.close()
                        return@launch
                    }
                    connection = opened
                    writer = opened.output.bufferedWriter()
                }
                opened.errors?.let { errors ->
                    scope.launch {
                        try {
                            errors.bufferedReader().useLines { lines ->
                                lines.forEach { line -> synchronized(stderr) {
                                    stderr.appendLine(line)
                                    if (stderr.length > 4096) stderr.delete(0, stderr.length - 4096)
                                } }
                            }
                        } catch (error: java.io.IOException) {
                            if (!closed) fail(error.message ?: "Could not read from the session.")
                        }
                    }
                }
                scope.launch {
                    try {
                        opened.input.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                if (line.isNotBlank()) {
                                    val event = appJson.decodeFromString<SessionEvent>(line)
                                    mutableState.update { it.receive(event) }
                                    if (event.type == "fatal") fail(event.error ?: "The Termux session stopped.")
                                    if ((event.type == "response" && event.command == "get_messages" && event.success) ||
                                        event.type == "snapshot") {
                                        if (event.type != "snapshot") mutableState.update {
                                            it.copy(phase = if (event.data?.isStreaming == true) ChatPhase.Responding else ChatPhase.Ready)
                                        }
                                        startup.complete(Unit)
                                    } else if (event.type == "response" && !event.success && !startup.isCompleted) {
                                        fail(event.error ?: "Could not connect to the session.")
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
                    synchronized(connectionLock) { connection?.close() }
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
        mutableState.update {
            if (it.phase == ChatPhase.Failed) it else it.copy(phase = ChatPhase.Failed, error = message, activity = PiActivity.Idle)
        }
        startup.completeExceptionally(IllegalStateException(message))
        synchronized(connectionLock) { runCatching { connection?.close() } }
    }

    fun close() {
        synchronized(connectionLock) {
            if (closed) return
            closed = true
            connection?.close()
            connection = null
            writer = null
        }
        scope.cancel()
    }
}
