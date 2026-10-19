package com.zoffl.mybot.ui.chatdrafts

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.chat.ChatScreen

class ChatDraftActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            var messages by remember { mutableStateOf(Sample) }
            ChatScreen(
                state = ChatState(phase = ChatPhase.Ready, messages = messages),
                onSend = { prompt ->
                    messages = messages + ChatMessage(ChatRole.User, prompt) +
                        ChatMessage(ChatRole.Assistant, "This is a preview of the production chat screen.")
                },
                onBack = { finish() },
                projectName = "Chat input",
                onClear = { messages = emptyList() },
            )
        }
    }
}

private val Sample = listOf(
    ChatMessage(ChatRole.User, "Make Enter send the message. Shift+Enter should add a new line."),
    ChatMessage(ChatRole.Assistant, "I'll check the composer and its keyboard handling."),
    ChatMessage(ChatRole.Assistant, List(3) { ChatContent.ToolCall("preview-1-$it") }),
    ChatMessage(ChatRole.Assistant, "Updated the key handler.\n\nEnter sends the message. Shift+Enter adds a new line. Blank messages are ignored.\n\nThe existing multiline input behavior is preserved.\n\n```kotlin\nif (!event.isShiftPressed) {\n    submit()\n}\n```"),
    ChatMessage(ChatRole.User, "What happens when I paste a longer message?"),
    ChatMessage(ChatRole.Assistant, "Pasted text stays in the composer. It should only send when you press Enter or tap Send.\n\nA multiline paste should keep every line break, including blank lines between paragraphs."),
    ChatMessage(ChatRole.Assistant, List(2) { ChatContent.ToolCall("preview-2-$it") }),
    ChatMessage(ChatRole.Assistant, "The composer can grow to five lines. After that, its text scrolls inside the input while the conversation keeps its own scroll position.\n\n```kotlin\nmaxLines = 5\nkeyboardOptions = KeyboardOptions(\n    imeAction = ImeAction.Send\n)\n```"),
    ChatMessage(ChatRole.User, "Keep the keyboard open after sending. I often send a few short messages in a row."),
    ChatMessage(ChatRole.Assistant, "That makes sense. Sending should clear the input and keep focus in the composer. The keyboard should stay open so you can continue typing."),
    ChatMessage(ChatRole.User, "And don't let an empty message through."),
    ChatMessage(ChatRole.Assistant, List(1) { ChatContent.ToolCall("preview-3-$it") }),
    ChatMessage(ChatRole.Assistant, "The submit action checks the text before sending:\n\n```kotlin\nif (prompt.isNotBlank()) {\n    onSend(prompt)\n    prompt = \"\"\n}\n```\n\nSpaces and line breaks alone do not create a new message."),
    ChatMessage(ChatRole.User, "Can you walk me through the edge cases?"),
    ChatMessage(ChatRole.Assistant, "The main cases are:\n\n- **Enter:** send the current message.\n- **Shift+Enter:** insert a new line.\n- **Empty input:** keep Send disabled.\n- **Pasted paragraphs:** preserve line breaks.\n- **Long input:** scroll within the composer.\n- **An active reply:** prevent another submission until the session is ready.\n\nThese are sample messages for reviewing the chat layout, rather than live test results."),
    ChatMessage(ChatRole.User, "Here's a longer prompt I'd normally send: review the input behavior, explain what changed, and make sure switching projects doesn't mix conversations. Keep the explanation short, but include enough detail for me to review it later."),
    ChatMessage(ChatRole.Assistant, "I would review the keyboard handler first, then check where the draft is stored.\n\nThe conversation and its unsent text need to belong to the selected project. Switching from one project to another should restore that project's conversation rather than carrying the previous draft across."),
    ChatMessage(ChatRole.Assistant, List(4) { ChatContent.ToolCall("preview-4-$it") }),
    ChatMessage(ChatRole.Assistant, "For example, the draft can be associated with the session:\n\n```kotlin\nvar prompt by rememberSaveable(sessionId) {\n    mutableStateOf(\"\")\n}\n```\n\nThat gives each session its own input state. The message history remains separate from the composer state."),
    ChatMessage(ChatRole.User, "What about reading older replies while the agent is responding?"),
    ChatMessage(ChatRole.Assistant, "You should be able to scroll through earlier messages without losing your place. The composer stays at the bottom of the screen while the conversation moves above it.\n\nA short answer, a longer explanation, and a code block all have different heights. This sample history includes each so you can judge the spacing during a longer scroll."),
    ChatMessage(ChatRole.User, "Show a slightly longer code example too."),
    ChatMessage(ChatRole.Assistant, "Here is a representative handler:\n\n```kotlin\nwhen {\n    event.key != Key.Enter -> false\n    event.isShiftPressed -> false\n    event.type == KeyEventType.KeyDown -> {\n        submit()\n        true\n    }\n    else -> true\n}\n```\n\nThe surrounding explanation uses the regular font. Only the code block uses monospace."),
    ChatMessage(ChatRole.User, "Good. Give me the review notes."),
    ChatMessage(ChatRole.Assistant, List(2) { ChatContent.ToolCall("preview-5-$it") }),
    ChatMessage(ChatRole.Assistant, "**Review notes**\n\nThe composer and conversation are separate scroll areas. Short messages remain easy to scan, while longer replies wrap naturally.\n\nCode blocks keep their indentation. Tool activity stays inline with the conversation. The header and Send button remain in place as you move through the history.\n\nThis is the end of the sample conversation. Scroll up to explore the earlier messages."),
)
