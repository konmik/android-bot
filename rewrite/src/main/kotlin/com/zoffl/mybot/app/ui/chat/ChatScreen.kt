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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.zoffl.mybot.app.util.Result
import java.io.Serializable
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private data class SubmittedDraft(val promptId: String, val text: String) : Serializable

@Composable
fun ChatScreen(
    destination: ChatDestination,
    onBack: () -> Unit,
    viewModel: ChatViewModel = koinViewModel(extras = chatArguments(destination)),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var draft by rememberSaveable { mutableStateOf("") }
    var submittedDraft by rememberSaveable { mutableStateOf<SubmittedDraft?>(null) }
    var draftRevision by remember { mutableIntStateOf(0) }
    var sending by remember { mutableStateOf(false) }
    var stoppingPromptId by remember { mutableStateOf<String?>(null) }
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
                    LaunchedEffect(submittedDraft, current.draftOutcome) {
                        val submitted = submittedDraft ?: return@LaunchedEffect
                        when (val outcome = current.draftOutcome) {
                            is ChatDraftOutcome.Finished -> if (outcome.promptId == submitted.promptId) {
                                submittedDraft = null
                                if (outcome.failed) draft = submitted.text
                            }
                            ChatDraftOutcome.Disconnected -> {
                                submittedDraft = null
                                draft = submitted.text
                            }
                            ChatDraftOutcome.Active -> Unit
                        }
                    }
                    ChatTranscript(current.transcript, Modifier.weight(1f).fillMaxWidth())
                    if (current.errorBanner != null) {
                        Text(
                            text = current.errorBanner,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    val runningPromptId = current.composer.runningPromptId
                    ChatComposer(
                        draft = draft,
                        onDraftChange = {
                            if (draft != it) {
                                draft = it
                                draftRevision++
                                submittedDraft = null
                            }
                        },
                        canSend = current.composer.canSend && !sending && draft.isNotBlank(),
                        onSend = {
                            scope.launch {
                                if (sending) return@launch
                                val message = draft
                                val revision = draftRevision
                                sending = true
                                try {
                                    val result = viewModel.submitPrompt(current.project, message)
                                    if (result is Result.Success && draftRevision == revision) {
                                        submittedDraft = SubmittedDraft(result.value, message)
                                        draft = ""
                                    }
                                } finally {
                                    sending = false
                                }
                            }
                        },
                        runningPromptId = runningPromptId,
                        canStop = runningPromptId != null && stoppingPromptId != runningPromptId,
                        onStop = { promptId ->
                            scope.launch {
                                if (stoppingPromptId == promptId) return@launch
                                stoppingPromptId = promptId
                                try {
                                    viewModel.requestStopPrompt(current.project, promptId)
                                } finally {
                                    if (stoppingPromptId == promptId) stoppingPromptId = null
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
private fun ChatTranscript(state: ChatTranscriptState, modifier: Modifier) {
    when (state) {
        ChatTranscriptState.Empty -> Box(modifier, contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.chat_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ChatTranscriptState.LoadingFirstMessage -> Box(modifier)
        is ChatTranscriptState.Messages -> LazyColumn(
            modifier = modifier,
            reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(16.dp),
        ) {
            item(key = "latest") { state.partial?.let { ChatMessage(it) } ?: Spacer(Modifier) }
            items(state.items.size, key = { index -> state.items.lastIndex - index }) { index ->
                ChatMessage(state.items[state.items.lastIndex - index])
            }
        }
    }
}

@Composable
private fun ChatMessage(message: ChatMessageItem) {
    val fromUser = message.author == ChatMessageAuthor.User
    val title = when (val author = message.author) {
        ChatMessageAuthor.User -> stringResource(R.string.chat_you)
        ChatMessageAuthor.Assistant -> stringResource(R.string.chat_pi)
        is ChatMessageAuthor.Tool -> author.name ?: stringResource(R.string.chat_tool)
        ChatMessageAuthor.Other -> null
    }
    val lines = message.parts.map { part ->
        when (part) {
            is ChatMessagePart.Text -> part.text
            is ChatMessagePart.ToolCall -> stringResource(R.string.chat_tool_call, part.name)
            ChatMessagePart.Image -> stringResource(R.string.chat_image)
        }
    }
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
                message.errorMessage?.let {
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
    runningPromptId: String?,
    canStop: Boolean,
    onStop: (String) -> Unit,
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
        if (runningPromptId != null) {
            TextButton(
                onClick = { onStop(runningPromptId) },
                enabled = canStop,
                modifier = Modifier.padding(bottom = 4.dp),
            ) {
                Text(stringResource(R.string.chat_stop))
            }
        }
        Button(
            onClick = onSend,
            enabled = canSend,
            modifier = Modifier.padding(bottom = 4.dp),
        ) {
            Text(stringResource(R.string.chat_send))
        }
    }
}
