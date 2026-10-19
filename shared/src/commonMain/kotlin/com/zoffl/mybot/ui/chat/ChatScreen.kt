package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRow
import com.zoffl.mybot.chat.ChatRole
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.model.rememberMarkdownState

@Composable
fun ChatScreen(
    state: ChatState,
    onSend: (String) -> Unit,
    onOpenMenu: (() -> Unit)? = null,
    notice: String? = null,
    projectName: String? = null,
    sessionId: String? = null,
    onClear: () -> Unit = {},
    changingProject: Boolean = false,
    appName: String = "Assistant",
) {
    var prompt by rememberSaveable(sessionId) { mutableStateOf("") }
    val submit = {
        if (!changingProject && state.phase == ChatPhase.Ready && prompt.isNotBlank()) {
            onSend(prompt)
            prompt = ""
        }
    }
    val scroll = rememberLazyListState()
    val rows = state.rows
    LaunchedEffect(rows.size, rows.lastOrNull()) {
        if (rows.isNotEmpty()) scroll.animateScrollToItem(rows.lastIndex)
    }
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Scaffold(modifier = Modifier.imePadding()) { insets ->
            Column(Modifier.fillMaxSize().padding(insets)) {
                Surface(tonalElevation = 2.dp) {
                    Column(Modifier.fillMaxWidth().padding(20.dp, 16.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            onOpenMenu?.let {
                                IconButton(onClick = it) {
                                    Icon(Icons.Default.Menu, contentDescription = "Menu")
                                }
                            }
                            if (projectName != null) TextButton(onClick = onClear, enabled = !changingProject) { Text("Clear") }
                        }
                        notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        Text(projectName ?: appName, style = MaterialTheme.typography.headlineMedium)
                        if (projectName != null) Text("Project mode", style = MaterialTheme.typography.labelMedium)
                        Text(when (state.phase) {
                            ChatPhase.Starting -> "Starting the session…"
                            ChatPhase.Ready -> "Ready"
                            ChatPhase.Responding -> "Responding…"
                            ChatPhase.Failed -> "Session unavailable"
                        }, style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (rows.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (state.phase == ChatPhase.Starting) CircularProgressIndicator(Modifier.size(24.dp))
                            Text("Start a conversation", style = MaterialTheme.typography.titleLarge)
                            Text("Your messages stay in this conversation.", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                } else {
                    LazyColumn(
                        state = scroll,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(rows) { row ->
                            val message = row as? ChatRow.Message
                            Box(Modifier.fillMaxWidth(), contentAlignment = if (message?.role == ChatRole.User) Alignment.CenterEnd else Alignment.CenterStart) {
                                Surface(
                                    modifier = Modifier.widthIn(max = 560.dp),
                                    shape = MaterialTheme.shapes.medium,
                                    color = if (message?.role == ChatRole.User) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                                ) {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        when (row) {
                                            is ChatRow.Message -> {
                                                Text(if (row.role == ChatRole.User) "You" else "Assistant", style = MaterialTheme.typography.labelMedium)
                                                SelectionContainer {
                                                    if (row.role == ChatRole.Assistant) {
                                                        Markdown(
                                                            markdownState = rememberMarkdownState(row.text.ifEmpty { "…" }, retainState = true),
                                                            modifier = Modifier.fillMaxWidth(),
                                                        )
                                                    } else {
                                                        Text(row.text.ifEmpty { "…" })
                                                    }
                                                }
                                            }
                                            is ChatRow.Tools -> Text("Tool [${row.count}]", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                state.error?.let { Text(it, modifier = Modifier.padding(16.dp, 8.dp), color = MaterialTheme.colorScheme.error) }
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        modifier = Modifier.weight(1f).onPreviewKeyEvent { event ->
                            if ((event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.isShiftPressed) {
                                if (event.type == KeyEventType.KeyDown) submit()
                                true
                            } else {
                                false
                            }
                        },
                        placeholder = { Text("Message") },
                        enabled = !changingProject && state.phase == ChatPhase.Ready,
                        maxLines = 5,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { submit() }),
                    )
                    Button(onClick = submit, enabled = !changingProject && state.phase == ChatPhase.Ready && prompt.isNotBlank()) {
                        Text("Send")
                    }
                }
            }
        }
    }
}
