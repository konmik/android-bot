package com.zoffl.mybot.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRow
import com.zoffl.mybot.chat.ChatRole
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.rememberMarkdownState
import com.mikepenz.markdown.model.State
import kotlinx.coroutines.flow.first

@Composable
fun ChatScreen(
    state: ChatState,
    onSend: (String) -> Unit,
    onBack: () -> Unit = {},
    notice: String? = null,
    projectName: String? = null,
    sessionId: String? = null,
    onClear: () -> Unit = {},
    changingProject: Boolean = false,
    appName: String = "Assistant",
    onDeviceControlSettings: () -> Unit = {},
    onLoadOlder: () -> Unit = {},
) {
    var prompt by rememberSaveable(sessionId) { mutableStateOf("") }
    val submit = {
        if (!changingProject && state.phase == ChatPhase.Ready && prompt.isNotBlank()) {
            onSend(prompt)
            prompt = ""
        }
    }
    val scroll = remember(sessionId ?: state.sessionId) { LazyListState() }
    val items = remember(state.messages) { state.items.asReversed() }
    val parsedMessages = remember(scroll) { mutableMapOf<String, State.Success>() }
    val newestKey = items.firstOrNull()?.key
    val newestAssistant = (items.firstOrNull()?.row as? ChatRow.Message)?.takeIf { it.role == ChatRole.Assistant }
    val newestMarkdown = key(scroll, newestKey) {
        newestAssistant?.let { rememberMarkdownState(it.text.ifEmpty { "…" }, retainState = true) }
    }
    val newestMarkdownState = newestMarkdown?.state?.collectAsState()?.value
    val previousNewestKey = remember(scroll) { mutableStateOf(newestKey) }
    var historyReady by remember(scroll) { mutableStateOf(false) }
    val stickToBottom = scroll.firstVisibleItemIndex == 0 && scroll.firstVisibleItemScrollOffset == 0
    val chatShape = RoundedCornerShape(8.dp)
    SideEffect {
        parsedMessages.keys.retainAll(items.mapTo(mutableSetOf()) { it.key })
        if (newestKey != null && newestMarkdownState is State.Success) {
            parsedMessages[newestKey] = newestMarkdownState
        }
        if (newestKey != previousNewestKey.value && newestKey != null && stickToBottom) {
            scroll.requestScrollToItem(0)
        }
        previousNewestKey.value = newestKey
    }
    LaunchedEffect(scroll, items.isNotEmpty(), newestMarkdownState) {
        if (items.isNotEmpty() && (newestMarkdown == null || newestMarkdownState is State.Success || newestMarkdownState is State.Error)) {
            historyReady = true
        }
    }
    LaunchedEffect(scroll, state.historyCursor, state.hasOlderMessages, state.loadingHistory, state.historyError, items.size) {
        if (state.hasOlderMessages && !state.loadingHistory && state.historyError == null) {
            snapshotFlow { scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
                .first { it >= (items.lastIndex - 5).coerceAtLeast(0) }
            onLoadOlder()
        }
    }
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        val body = TextStyle(
            color = MaterialTheme.colorScheme.onSurface,
            fontFamily = FontFamily.Default,
            fontWeight = FontWeight.Normal,
            fontSize = 14.sp,
            lineHeight = 23.sp,
        )
        Scaffold(modifier = Modifier.imePadding()) { insets ->
            Column(Modifier.fillMaxSize().padding(insets)) {
                Surface(tonalElevation = 2.dp) {
                    Column(Modifier.fillMaxWidth().padding(10.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = onBack) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                            }
                            Text(projectName ?: "Chat", modifier = Modifier.weight(1f).padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge)
                            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                PiStatus(state.activity, state.thinkingLevel)
                            }
                            TextButton(onClick = onClear, enabled = !changingProject) { Text("New") }
                        }
                        notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    if (items.isEmpty()) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                if (state.phase == ChatPhase.Starting) CircularProgressIndicator(Modifier.size(24.dp))
                                Text("Start a conversation", style = MaterialTheme.typography.titleLarge)
                                Text("Your messages stay in this conversation.", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    } else if (!historyReady && newestMarkdown != null && newestMarkdownState !is State.Success && newestMarkdownState !is State.Error) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(24.dp))
                        }
                    } else {
                        LazyColumn(
                            state = scroll,
                            reverseLayout = true,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.Bottom),
                        ) {
                            items(items, key = { it.key }) { item ->
                                when (val row = item.row) {
                                    is ChatRow.Message -> {
                                        if (row.role == ChatRole.User) {
                                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                                                Surface(
                                                    modifier = Modifier.padding(start = 36.dp),
                                                    shape = chatShape,
                                                    color = MaterialTheme.colorScheme.primaryContainer,
                                                ) {
                                                    SelectionContainer {
                                                        Text(row.text.ifEmpty { "…" }, modifier = Modifier.padding(14.dp), style = body)
                                                    }
                                                }
                                            }
                                        } else {
                                            val content = row.text.ifEmpty { "\u2026" }
                                            val cachedMarkdown = parsedMessages[item.key]
                                            val parsedMarkdown = if (item.key == newestKey && newestMarkdownState != null) {
                                                newestMarkdownState
                                            } else if (cachedMarkdown?.content == content) {
                                                cachedMarkdown
                                            } else {
                                                rememberMarkdownState(content, retainState = true).state.collectAsState().value
                                            }
                                            val displayedMarkdown = if (parsedMarkdown is State.Loading && cachedMarkdown != null) cachedMarkdown else parsedMarkdown
                                            SideEffect {
                                                if (parsedMarkdown is State.Success) parsedMessages[item.key] = parsedMarkdown
                                            }
                                            SelectionContainer {
                                                Markdown(
                                                    state = displayedMarkdown,
                                                    animations = markdownAnimations(animateTextSize = { fillMaxWidth().animateContentSize() }),
                                                    dimens = markdownDimens(codeBackgroundCornerSize = 0.dp),
                                                    typography = markdownTypography(
                                                        text = body,
                                                        paragraph = body,
                                                        inlineCode = body,
                                                        code = body.copy(fontFamily = FontFamily.Monospace),
                                                    ),
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                            }
                                        }
                                    }
                                    is ChatRow.Tools -> Text("Tool [${row.count}]", style = body, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (state.hasOlderMessages) {
                                item(key = "history-loading") {
                                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        if (state.historyError != null) {
                                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                Text(state.historyError, color = MaterialTheme.colorScheme.error)
                                                TextButton(onClick = onLoadOlder) { Text("Retry") }
                                            }
                                        } else if (state.loadingHistory) {
                                            CircularProgressIndicator(Modifier.size(24.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Column(
                        Modifier.fillMaxWidth().padding(16.dp),
                    ) {
                        state.error?.let { Text(it, modifier = Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error) }
                        if (state.requiresDeviceControlAccess) {
                            Snackbar(
                                modifier = Modifier.padding(bottom = 8.dp),
                                action = {
                                    TextButton(onClick = onDeviceControlSettings) { Text("Accessibility settings") }
                                },
                            ) { Text("Device control needs accessibility access.") }
                        }
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = chatShape,
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                        ) {
                            Column(Modifier.fillMaxWidth().padding(start = 10.dp, top = 4.dp, end = 8.dp, bottom = 8.dp)) {
                                Box(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                                    BasicTextField(
                                        value = prompt,
                                        onValueChange = { prompt = it },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 26.dp, max = 120.dp).onPreviewKeyEvent { event ->
                                            if ((event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.isShiftPressed) {
                                                if (event.type == KeyEventType.KeyDown) submit()
                                                true
                                            } else {
                                                false
                                            }
                                        },
                                        textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontFamily = FontFamily.Default, fontSize = 16.sp, lineHeight = 24.sp),
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        enabled = !changingProject && state.phase == ChatPhase.Ready,
                                        maxLines = 5,
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                        keyboardActions = KeyboardActions(onSend = { submit() }),
                                        decorationBox = { inner ->
                                            Box {
                                                if (prompt.isEmpty()) Text("Message", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp, fontFamily = FontFamily.Default)
                                                inner()
                                            }
                                        },
                                    )
                                }
                                FilledIconButton(onClick = submit, enabled = !changingProject && state.phase == ChatPhase.Ready && prompt.isNotBlank(), shape = chatShape, modifier = Modifier.align(Alignment.End).size(36.dp)) {
                                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
