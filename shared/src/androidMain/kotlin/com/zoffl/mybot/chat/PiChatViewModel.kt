package com.zoffl.mybot.chat

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.pi.promptCommand
import com.zoffl.mybot.pi.receive
import com.zoffl.mybot.pi.startPiProcess
import com.zoffl.mybot.pi.stopPiProcess
import java.io.BufferedWriter
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

class PiChatViewModel(application: Application) : AndroidViewModel(application) {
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
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val child = startPiProcess(getApplication())
                process = child
                if (closed) {
                    child.destroy()
                    return@launch
                }
                writer = child.outputStream.bufferedWriter()
                viewModelScope.launch(Dispatchers.IO) {
                    child.errorStream.bufferedReader().useLines { lines ->
                        lines.forEach { line -> synchronized(stderr) {
                            stderr.appendLine(line)
                            if (stderr.length > 4096) stderr.delete(0, stderr.length - 4096)
                        } }
                    }
                }
                viewModelScope.launch(Dispatchers.IO) {
                    try {
                        child.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                if (line.isNotBlank()) {
                                    val event = JSONObject(line)
                                    mutableState.update { it.receive(event) }
                                    if (event.optString("type") == "response" &&
                                        event.optString("command") == "get_messages" && event.optBoolean("success")) {
                                        mutableState.update { it.copy(phase = ChatPhase.Ready) }
                                        startup.complete(Unit)
                                    }
                                }
                            }
                        }
                        if (!closed) fail("pi-durable stopped. " + synchronized(stderr) { stderr.toString().trim() })
                    } catch (error: Exception) {
                        if (!closed) fail(error.message ?: "Could not read from pi-durable.")
                    }
                }
                command(JSONObject().put("type", "get_state"))
                command(JSONObject().put("type", "get_messages"))
                withTimeout(60_000) { startup.await() }
            } catch (error: Exception) {
                if (!closed) {
                    fail(error.message ?: "Could not start pi-durable.")
                    process?.destroy()
                }
            }
        }
    }

    fun send(prompt: String) {
        if (prompt.isBlank() || mutableState.value.phase != ChatPhase.Ready) return
        mutableState.update { it.copy(phase = ChatPhase.Responding, error = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                command(promptCommand(nextId(), prompt))
            } catch (error: Exception) {
                fail(error.message ?: "Could not send the prompt.")
            }
        }
    }

    private fun nextId() = "android-${commandIds.incrementAndGet()}"

    private suspend fun command(command: JSONObject) = writerMutex.withLock {
        if (!command.has("id")) command.put("id", nextId())
        val output = checkNotNull(writer) { "pi-durable is not running." }
        output.write(command.toString())
        output.newLine()
        output.flush()
    }

    private fun fail(message: String) {
        mutableState.update { it.copy(phase = ChatPhase.Failed, error = message) }
        startup.completeExceptionally(IllegalStateException(message))
    }

    override fun onCleared() {
        closed = true
        stopPiProcess(process, writer)
        super.onCleared()
    }
}
