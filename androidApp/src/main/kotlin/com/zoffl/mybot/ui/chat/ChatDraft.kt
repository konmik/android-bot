package com.zoffl.mybot.ui.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.zoffl.mybot.chat.ChatImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ChatDraftState(val prompt: TextFieldValue = TextFieldValue(), val attachments: List<ChatImage> = emptyList())

internal class ChatDraftViewModel(savedState: SavedStateHandle) : ViewModel() {
    val draft = ChatDraft(savedState)
}

internal class ChatDraft(private val savedState: SavedStateHandle) {
    private val mutableState = MutableStateFlow(ChatDraftState(
        prompt = TextFieldValue(savedState["prompt"] ?: "",
            TextRange(savedState["selectionStart"] ?: 0, savedState["selectionEnd"] ?: 0)),
        attachments = savedState.get<ArrayList<String>>("attachments").orEmpty()
            .chunked(2).map { ChatImage(it[0], it[1]) },
    ))
    val state = mutableState.asStateFlow()

    fun save(prompt: TextFieldValue, attachments: List<ChatImage>) {
        mutableState.value = ChatDraftState(prompt = prompt, attachments = attachments)
        savedState["prompt"] = prompt.text
        savedState["selectionStart"] = prompt.selection.start
        savedState["selectionEnd"] = prompt.selection.end
        savedState["attachments"] = ArrayList(attachments.flatMap { listOf(it.path, it.mimeType) })
    }
}
