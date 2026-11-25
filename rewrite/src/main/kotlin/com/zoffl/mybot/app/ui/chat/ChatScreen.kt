package com.zoffl.mybot.app.ui.chat

import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.zoffl.mybot.app.R
import com.zoffl.mybot.app.gateway.PiMessage
import com.zoffl.mybot.app.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun ChatScreen(
    destination: ChatDestination,
    onBack: () -> Unit,
    viewModel: ChatViewModel = koinViewModel(extras = chatArguments(destination)),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var draft by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            ChatHeader(destination.project, onBack)
            when (val current = state) {
                ChatState.Loading -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Spacer(Modifier.weight(1f))
                }
                is ChatState.Unavailable -> Box(
                    Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(current.error, color = MaterialTheme.colorScheme.error)
                }
                is ChatState.Ready -> {
                    ChatTranscript(current, Modifier.weight(1f).fillMaxWidth())
                    val error = current.connectionError
                        ?: current.sendError?.takeUnless { it == current.messages.lastOrNull()?.errorMessage }
                    if (error != null) {
                        Text(
                            text = error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    ChatComposer(
                        draft = draft,
                        onDraftChange = { draft = it },
                        canSend = current.connectionError == null && !current.busy && !sending && draft.isNotBlank(),
                        onSend = {
                            scope.launch {
                                if (sending) return@launch
                                val message = draft
                                draft = ""
                                sending = true
                                try {
                                    if (viewModel.send(current.directory, message) is Result.Failure && draft.isEmpty()) {
                                        draft = message
                                    }
                                } finally {
                                    sending = false
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun chatArguments(destination: ChatDestination): CreationExtras {
    val owner = LocalViewModelStoreOwner.current as HasDefaultViewModelProviderFactory
    val arguments = Bundle().apply { putString(CHAT_PROJECT, destination.project) }
    return MutableCreationExtras(owner.defaultViewModelCreationExtras).apply { set(DEFAULT_ARGS_KEY, arguments) }
}

@Composable
private fun ChatHeader(project: String, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.chat_back)) }
        Text(
            project,
            modifier = Modifier.padding(vertical = 12.dp).semantics { heading() },
            style = MaterialTheme.typography.headlineSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    HorizontalDivider()
}

@Composable
private fun ChatTranscript(state: ChatState.Ready, modifier: Modifier) {
    if (state.messages.isEmpty() && state.partial == null) {
        Box(modifier, contentAlignment = Alignment.Center) {
            if (!state.busy) {
                Text(stringResource(R.string.chat_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        return
    }
    LazyColumn(
        modifier = modifier,
        reverseLayout = true,
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(16.dp),
    ) {
        item(key = "latest") { state.partial?.let { ChatMessage(it) } ?: Spacer(Modifier) }
        items(state.messages.size, key = { index -> state.messages.lastIndex - index }) { index ->
            ChatMessage(state.messages[state.messages.lastIndex - index])
        }
    }
}

@Composable
private fun ChatMessage(message: PiMessage) {
    val fromUser = message.role == "user"
    val title = when (message.role) {
        "user" -> stringResource(R.string.chat_you)
        "assistant" -> stringResource(R.string.chat_pi)
        "toolResult" -> message.toolName ?: stringResource(R.string.chat_tool)
        else -> null
    }
    val lines = message.content.mapNotNull { part ->
        when (part.type) {
            "text" -> part.text?.takeUnless { it.isBlank() }
            "toolCall" -> part.name?.let { stringResource(R.string.chat_tool_call, it) }
            "image" -> stringResource(R.string.chat_image)
            else -> null
        }
    }
    if (lines.isEmpty() && message.errorMessage.isNullOrBlank()) return
    Box(Modifier.fillMaxWidth(), contentAlignment = if (fromUser) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(
            modifier = Modifier.widthIn(max = 520.dp),
            shape = MaterialTheme.shapes.medium,
            color = if (fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (title != null) Text(title, style = MaterialTheme.typography.labelMedium)
                if (lines.isNotEmpty()) {
                    SelectionContainer {
                        Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodyLarge)
                    }
                }
                message.errorMessage?.takeUnless { it.isBlank() }?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun ChatComposer(
    draft: String,
    onDraftChange: (String) -> Unit,
    canSend: Boolean,
    onSend: () -> Unit,
) {
    HorizontalDivider()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = draft,
            onValueChange = onDraftChange,
            modifier = Modifier.weight(1f),
            label = { Text(stringResource(R.string.chat_message)) },
            maxLines = 4,
        )
        Button(onClick = onSend, enabled = canSend, modifier = Modifier.padding(bottom = 4.dp)) {
            Text(stringResource(R.string.chat_send))
        }
    }
}
