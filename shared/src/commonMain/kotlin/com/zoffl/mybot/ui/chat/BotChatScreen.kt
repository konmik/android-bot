package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.zoffl.mybot.chat.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable
fun BotChatScreen(
    state: ChatState,
    runs: List<ScheduledRun>,
    loadTranscript: suspend (ScheduledRun, Long?) -> TranscriptPage,
    onSend: (String) -> Unit,
    onBack: () -> Unit = {},
    notice: String? = null,
    projectName: String? = null,
    sessionId: String? = null,
    onClear: () -> Unit = {},
    changingProject: Boolean = false,
    appName: String = "Assistant",
    onLoadOlder: () -> Unit = {},
    onSendImages: ((String, List<ChatImage>) -> Boolean)? = null,
) {
    var selection by rememberSaveable(stateSaver = Saver(
        save = { value: BotConversation -> when (value) { BotConversation.Automatic -> "auto"; BotConversation.Chat -> ""; is BotConversation.Run -> value.id } },
        restore = { value -> when (value) { "auto" -> BotConversation.Automatic; "" -> BotConversation.Chat; else -> BotConversation.Run(value) } },
    )) { mutableStateOf<BotConversation>(BotConversation.Automatic) }
    val run = when (val chosen = selection) {
        BotConversation.Automatic -> runs.firstOrNull().takeIf { state.phase == ChatPhase.Ready && state.sessionId == sessionId && state.messages.isEmpty() }
        BotConversation.Chat -> null
        is BotConversation.Run -> runs.find { it.id == chosen.id }
    }
    LaunchedEffect(selection, runs) {
        if (selection is BotConversation.Run && run == null) selection = BotConversation.Chat
    }
    var expanded by remember { mutableStateOf(false) }
    val selector: @Composable () -> Unit = {
        if (runs.isNotEmpty()) Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(horizontal = 10.dp)) {
            TextButton(onClick = { expanded = true }) { Text(run?.label ?: "Chat") }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text("Chat") }, onClick = { selection = BotConversation.Chat; expanded = false })
                runs.forEach { item ->
                    DropdownMenuItem(text = { Text(item.label) }, onClick = { selection = BotConversation.Run(item.id); expanded = false })
                }
            }
        }
    }
    val saved = rememberSaveableStateHolder()
    saved.SaveableStateProvider(run?.id ?: "chat") {
        if (run == null) ChatScreen(state, onSend, onBack, notice, projectName, sessionId, onClear, changingProject, appName, onLoadOlder, onSendImages, conversationSelector = selector)
        else key(run.id) {
            ScheduledRunView(run, loadTranscript, onBack, projectName, appName, selector)
        }
    }
}

private val ScheduledRun.label: String get() = "${startedLabel} - $status"

@Composable
private fun ScheduledRunView(
    run: ScheduledRun,
    loadTranscript: suspend (ScheduledRun, Long?) -> TranscriptPage,
    onBack: () -> Unit,
    projectName: String?,
    appName: String,
    selector: @Composable () -> Unit,
) {
    var state by remember { mutableStateOf(ChatState(sessionId = run.sessionId)) }
    val scope = rememberCoroutineScope()
    val mutex = remember { Mutex() }
    val loader by rememberUpdatedState(loadTranscript)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(run.status, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        do {
            mutex.withLock {
                try {
                    var page = loader(run, null)
                    var messages = page.messages
                    val existing = state.messages.mapNotNull { it.id }.toSet()
                    while (existing.isNotEmpty() && page.before != null && messages.none { it.id in existing }) {
                        page = loader(run, page.before)
                        messages = page.messages + messages
                    }
                    currentCoroutineContext().ensureActive()
                    val previous = state.messages
                    val overlap = messages.firstOrNull { it.id in existing }?.id
                    val prefix = previous.take(previous.indexOfFirst { it.id == overlap }.coerceAtLeast(0))
                    state = ChatState(phase = ChatPhase.Ready, sessionId = run.sessionId,
                        messages = prefix + messages, error = run.error,
                        historyCursor = if (prefix.isEmpty()) page.before?.toString() else state.historyCursor,
                        hasOlderMessages = if (prefix.isEmpty()) page.before != null else state.hasOlderMessages)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    state = state.copy(phase = ChatPhase.Failed, error = error.message ?: "Could not read this run.")
                }
            }
            if (run.status == "running") delay(2000)
        } while (run.status == "running")
        }
    }
    ChatScreen(state, {}, onBack, notice = listOfNotNull(run.taskName, run.status).joinToString(" - "),
        projectName = projectName, sessionId = run.sessionId, appName = appName, readOnly = true, conversationSelector = selector,
        onLoadOlder = {
            scope.launch {
                mutex.withLock {
                    val before = state.historyCursor?.toLongOrNull() ?: return@withLock
                    state = state.copy(loadingHistory = true, historyError = null)
                    try {
                        val page = loader(run, before)
                        currentCoroutineContext().ensureActive()
                        state = state.copy(messages = (page.messages + state.messages).distinctBy { it.id },
                            historyCursor = page.before?.toString(), hasOlderMessages = page.before != null, loadingHistory = false)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        state = state.copy(loadingHistory = false, historyError = error.message ?: "Could not read older messages.")
                    }
                }
            }
        })
}
