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
import com.zoffl.mybot.app.gateway.pi.PiMessage
import com.zoffl.mybot.app.gateway.pi.PiMessagePart
import com.zoffl.mybot.app.gateway.pi.PiMessageRole
import com.zoffl.mybot.app.util.Result
import java.io.Serializable
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private data class SubmittedDraft(val promptId: String, val text: String) : Serializable

private enum class SubmittedDraftResolution {
    Keep,
    Clear,
    Restore,
}

private fun resolveSubmittedDraft(
    submitted: SubmittedDraft,
    outcome: ChatPromptOutcome,
): SubmittedDraftResolution = when (outcome) {
    ChatPromptOutcome.Disconnected -> SubmittedDraftResolution.Restore
    is ChatPromptOutcome.Finished -> when {
        outcome.promptId != submitted.promptId -> SubmittedDraftResolution.Keep
        outcome.failed -> SubmittedDraftResolution.Restore
        else -> SubmittedDraftResolution.Clear
    }
    ChatPromptOutcome.Pending -> SubmittedDraftResolution.Keep
}

@Composable
fun ChatScreen(
    destination: ChatDestination,
    onBack: () -> Unit,
    viewModel: ChatViewModel = koinViewModel(extras = chatCreationExtras(destination)),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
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
                    ChatComposer(
                        state = current.composer,
                        onSubmitPrompt = viewModel::submitPrompt,
                        onStopPrompt = viewModel::stopPrompt,
                    )
                }
            }
        }
    }
}

@Composable
private fun chatCreationExtras(destination: ChatDestination): CreationExtras {
    val owner = LocalViewModelStoreOwner.current as HasDefaultViewModelProviderFactory
    val arguments = Bundle().apply { putString(CHAT_PROJECT_KEY, destination.project) }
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
            items(state.items.size, key = { index -> state.items.lastIndex - index }) { index ->
                ChatMessage(state.items[state.items.lastIndex - index])
            }
        }
    }
}

@Composable
private fun ChatMessage(message: PiMessage) {
    val fromUser = message.role == PiMessageRole.User
    val title = messageTitle(message.role)
    val lines = message.parts.map { messagePartText(it) }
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
private fun messageTitle(role: PiMessageRole): String? = when (role) {
    PiMessageRole.User -> stringResource(R.string.chat_you)
    PiMessageRole.Assistant -> stringResource(R.string.chat_pi)
    is PiMessageRole.ToolResult -> role.toolName ?: stringResource(R.string.chat_tool)
    PiMessageRole.System, PiMessageRole.Other -> null
}

@Composable
private fun messagePartText(part: PiMessagePart): String = when (part) {
    is PiMessagePart.Text -> part.text
    is PiMessagePart.ToolCall -> stringResource(R.string.chat_tool_call, part.name)
    PiMessagePart.Image -> stringResource(R.string.chat_image)
}

@Composable
private fun ChatComposer(
    state: ChatComposerState,
    onSubmitPrompt: suspend (String) -> Result<String, String>,
    onStopPrompt: suspend (String) -> Result<Unit, String>,
) {
    var draft by rememberSaveable { mutableStateOf("") }
    var submittedDraft by rememberSaveable { mutableStateOf<SubmittedDraft?>(null) }
    var sending by remember { mutableStateOf(false) }
    var stoppingPromptId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(submittedDraft, state.promptOutcome) {
        val submitted = submittedDraft ?: return@LaunchedEffect
        val resolution = resolveSubmittedDraft(submitted, state.promptOutcome)
        if (resolution != SubmittedDraftResolution.Keep) {
            submittedDraft = null
            if (resolution == SubmittedDraftResolution.Restore) draft = submitted.text
        }
    }
    HorizontalDivider()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = draft,
            onValueChange = {
                if (draft != it) {
                    draft = it
                    submittedDraft = null
                }
            },
            modifier = Modifier.weight(1f),
            label = { Text(stringResource(R.string.chat_message)) },
            maxLines = 4,
        )
        if (state.runningPromptId != null) {
            val promptId = state.runningPromptId
            TextButton(
                onClick = {
                    stoppingPromptId = promptId
                    scope.launch {
                        try {
                            onStopPrompt(promptId)
                        } finally {
                            if (stoppingPromptId == promptId) stoppingPromptId = null
                        }
                    }
                },
                enabled = state.canStop && stoppingPromptId != promptId,
                modifier = Modifier.padding(bottom = 4.dp),
            ) {
                Text(stringResource(R.string.chat_stop))
            }
        }
        Button(
            onClick = {
                val message = draft
                sending = true
                scope.launch {
                    try {
                        val result = onSubmitPrompt(message)
                        if (result is Result.Success && draft == message) {
                            submittedDraft = SubmittedDraft(result.value, message)
                            draft = ""
                        }
                    } finally {
                        sending = false
                    }
                }
            },
            enabled = state.canSend && !sending && draft.isNotBlank(),
            modifier = Modifier.padding(bottom = 4.dp),
        ) {
            Text(stringResource(R.string.chat_send))
        }
    }
}
