package com.zoffl.mybot.ui.chatdrafts

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.rememberMarkdownState
import com.mikepenz.markdown.model.markdownDimens
import kotlinx.coroutines.launch

class ChatDraftActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { ChatDraft() }
    }
}

private data class DraftMessage(val role: String, val text: String)

private val ChatCardShape = RoundedCornerShape(8.dp)

private val Sample = listOf(
    DraftMessage("You", "Make Enter send the message. Shift+Enter should add a new line."),
    DraftMessage("Assistant", "I'll check the composer and its keyboard handling."),
    DraftMessage("Tool", "Tool [3]"),
    DraftMessage("Assistant", "Updated the key handler.\n\nEnter sends the message. Shift+Enter adds a new line. Blank messages are ignored.\n\nThe existing multiline input behavior is preserved.\n\n```kotlin\nif (!event.isShiftPressed) {\n    submit()\n}\n```"),
    DraftMessage("You", "What happens when I paste a longer message?"),
    DraftMessage("Assistant", "Pasted text stays in the composer. It should only send when you press Enter or tap Send.\n\nA multiline paste should keep every line break, including blank lines between paragraphs."),
    DraftMessage("Tool", "Tool [2]"),
    DraftMessage("Assistant", "The composer can grow to five lines. After that, its text scrolls inside the input while the conversation keeps its own scroll position.\n\n```kotlin\nmaxLines = 5\nkeyboardOptions = KeyboardOptions(\n    imeAction = ImeAction.Send\n)\n```"),
    DraftMessage("You", "Keep the keyboard open after sending. I often send a few short messages in a row."),
    DraftMessage("Assistant", "That makes sense. Sending should clear the input and keep focus in the composer. The keyboard should stay open so you can continue typing."),
    DraftMessage("You", "And don't let an empty message through."),
    DraftMessage("Tool", "Tool [1]"),
    DraftMessage("Assistant", "The submit action checks the text before sending:\n\n```kotlin\nif (prompt.isNotBlank()) {\n    onSend(prompt)\n    prompt = \"\"\n}\n```\n\nSpaces and line breaks alone do not create a new message."),
    DraftMessage("You", "Can you walk me through the edge cases?"),
    DraftMessage("Assistant", "The main cases are:\n\n- **Enter:** send the current message.\n- **Shift+Enter:** insert a new line.\n- **Empty input:** keep Send disabled.\n- **Pasted paragraphs:** preserve line breaks.\n- **Long input:** scroll within the composer.\n- **An active reply:** prevent another submission until the session is ready.\n\nThese are sample messages for reviewing the chat layout, rather than live test results."),
    DraftMessage("You", "Here's a longer prompt I'd normally send: review the input behavior, explain what changed, and make sure switching projects doesn't mix conversations. Keep the explanation short, but include enough detail for me to review it later."),
    DraftMessage("Assistant", "I would review the keyboard handler first, then check where the draft is stored.\n\nThe conversation and its unsent text need to belong to the selected project. Switching from one project to another should restore that project's conversation rather than carrying the previous draft across."),
    DraftMessage("Tool", "Tool [4]"),
    DraftMessage("Assistant", "For example, the draft can be associated with the session:\n\n```kotlin\nvar prompt by rememberSaveable(sessionId) {\n    mutableStateOf(\"\")\n}\n```\n\nThat gives each session its own input state. The message history remains separate from the composer state."),
    DraftMessage("You", "What about reading older replies while the agent is responding?"),
    DraftMessage("Assistant", "You should be able to scroll through earlier messages without losing your place. The composer stays at the bottom of the screen while the conversation moves above it.\n\nA short answer, a longer explanation, and a code block all have different heights. This sample history includes each so you can judge the spacing during a longer scroll."),
    DraftMessage("You", "Show a slightly longer code example too."),
    DraftMessage("Assistant", "Here is a representative handler:\n\n```kotlin\nwhen {\n    event.key != Key.Enter -> false\n    event.isShiftPressed -> false\n    event.type == KeyEventType.KeyDown -> {\n        submit()\n        true\n    }\n    else -> true\n}\n```\n\nThe surrounding explanation uses the regular font. Only the code block uses monospace."),
    DraftMessage("You", "Good. Give me the review notes."),
    DraftMessage("Tool", "Tool [2]"),
    DraftMessage("Assistant", "**Review notes**\n\nThe composer and conversation are separate scroll areas. Short messages remain easy to scan, while longer replies wrap naturally.\n\nCode blocks keep their indentation. Tool activity stays inline with the conversation. The header and Send button remain in place as you move through the history.\n\nThis is the end of the sample conversation. Scroll up to explore the earlier messages."),
)

@Composable
private fun ChatDraft() {
    val ink = Color(0xFFE3E9F0)
    val muted = Color(0xFF9BAABA)
    val background = Color(0xFF111A24)
    val accent = Color(0xFF8DDFC6)
    val font = FontFamily.Default
    var messages by remember { mutableStateOf(Sample) }
    var prompt by rememberSaveable { mutableStateOf("") }
    var project by rememberSaveable { mutableStateOf<String?>("Chat input") }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    var composerHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val view = LocalView.current
    val send = {
        if (prompt.isNotBlank()) {
            messages = messages + DraftMessage("You", prompt.trim()) + DraftMessage("Assistant", "This is a draft preview of the conversation layout.")
            prompt = ""
        }
    }
    LaunchedEffect(messages.size) {
        if (messages.size > Sample.size) {
            withFrameNanos { }
            scroll.animateScrollTo(scroll.maxValue)
        }
    }
    SideEffect {
        (view.context as ComponentActivity).window.insetsController?.setSystemBarsAppearance(
            0,
            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
        )
    }
    BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }
    MaterialTheme(colorScheme = darkColorScheme(primary = accent, background = background, surface = background)) {
        ModalNavigationDrawer(drawerState = drawer, drawerContent = {
            ModalDrawerSheet {
                Text("Assistant", Modifier.padding(24.dp), style = MaterialTheme.typography.headlineMedium)
                NavigationDrawerItem(label = { Text("Chat") }, selected = project == null, onClick = {
                    project = null; messages = emptyList(); prompt = ""; scope.launch { drawer.close() }
                }, modifier = Modifier.padding(horizontal = 12.dp))
                Text("Projects", Modifier.padding(24.dp, 12.dp), style = MaterialTheme.typography.titleMedium)
                NavigationDrawerItem(label = { Text("Chat input") }, selected = project != null, onClick = {
                    project = "Chat input"; messages = Sample; prompt = ""; scope.launch { drawer.close() }
                }, modifier = Modifier.padding(horizontal = 12.dp))
            }
        }) {
            Surface(color = background, contentColor = ink, modifier = Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).imePadding()) {
                    Header(project, accent, onMenu = { scope.launch { drawer.open() } }, onClear = { messages = emptyList() })
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (messages.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("Start a conversation", fontSize = 22.sp)
                                Text("Your messages stay in this conversation.", color = muted, fontSize = 13.sp)
                            }
                        }
                    } else {
                        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(
                            start = 16.dp, top = 16.dp, end = 16.dp,
                            bottom = with(density) { composerHeight.toDp() } + 16.dp,
                        ),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            messages.forEach { message ->
                                DraftMessageContent(message, muted)
                            }
                        }
                    }
                    val field = @Composable {
                        BasicTextField(value = prompt, onValueChange = { prompt = it },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 26.dp, max = 120.dp).onPreviewKeyEvent { event ->
                                if ((event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.isShiftPressed) {
                                    if (event.type == KeyEventType.KeyDown) send()
                                    true
                                } else false
                            }, textStyle = TextStyle(color = ink, fontSize = 16.sp, lineHeight = 24.sp, fontFamily = font),
                            cursorBrush = SolidColor(accent), maxLines = 5,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send() }),
                            decorationBox = { inner -> Box { if (prompt.isEmpty()) Text("Message", color = muted, fontSize = 16.sp, fontFamily = font); inner() } })
                    }
                    Card(
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .onSizeChanged { composerHeight = it.height }.padding(16.dp),
                        shape = ChatCardShape,
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2937)),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(start = 10.dp, top = 4.dp, end = 4.dp, bottom = 4.dp)) {
                            Box(Modifier.fillMaxWidth().padding(top = 8.dp)) { field() }
                            FilledIconButton(onClick = send, enabled = prompt.isNotBlank(),
                                modifier = Modifier.align(Alignment.End).size(36.dp)) {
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

@Composable
private fun Header(project: String?, accent: Color, onMenu: () -> Unit, onClear: () -> Unit) {
    Surface(color = Color(0xFF0A111A)) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onMenu) {
                Column(Modifier.size(20.dp).semantics { contentDescription = "Menu" }, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    repeat(3) { Box(Modifier.fillMaxWidth().height(1.5.dp).background(accent)) }
                }
            }
            Text(project.orEmpty(), modifier = Modifier.weight(1f).padding(start = 8.dp), fontSize = 19.sp, fontWeight = FontWeight.Bold)
            if (project != null) TextButton(onClick = onClear) { Text("Clear", color = accent) }
        }
    }
}

@Composable
private fun DraftMessageContent(message: DraftMessage, muted: Color) {
    when (message.role) {
        "Tool" -> Text(message.text, fontSize = 12.sp, color = muted)
        "You" -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Surface(color = Color(0xFF203344),
                modifier = Modifier.padding(start = 36.dp).border(1.dp, Color(0xFF2C3D4E), ChatCardShape),
                shape = ChatCardShape) {
                SelectionContainer {
                    Text(message.text, modifier = Modifier.padding(14.dp), fontSize = 14.sp, lineHeight = 23.sp)
                }
            }
        }
        else -> SelectionContainer {
            val body = TextStyle(fontFamily = FontFamily.Default, fontSize = 14.sp, lineHeight = 23.sp)
            Markdown(
                markdownState = rememberMarkdownState(message.text, retainState = true),
                dimens = markdownDimens(codeBackgroundCornerSize = 0.dp),
                typography = markdownTypography(text = body, paragraph = body, inlineCode = body,
                    code = body.copy(fontFamily = FontFamily.Monospace)),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
