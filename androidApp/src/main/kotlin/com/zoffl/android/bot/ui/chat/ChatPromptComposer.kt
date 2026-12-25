package com.zoffl.android.bot.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.stateful.speech.error
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.LoadingPill
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.components.buttonFrameBorder

@Composable
fun ChatPromptComposer(
    state: ChatComposerState,
    attachments: List<ChatImage>,
    isImporting: Boolean,
    sendEnabled: Boolean,
    steerEnabled: Boolean,
    dictationEnabled: Boolean,
    editorValue: TextFieldValue,
    onEditorValueChange: (TextFieldValue) -> Unit,
    onRemoveAttachment: (ChatImage) -> Unit,
    onSend: () -> Unit,
    onSteer: () -> Unit,
    onToggleDictation: () -> Unit,
    onCancelDictation: () -> Unit,
    attachmentMenu: @Composable () -> Unit,
) {
    val onSendPrompt: () -> Unit = { if (sendEnabled) onSend() }
    val chatShape = RoundedCornerShape(8.dp)
    val composerPadding = 16.dp
    val background = MaterialTheme.colorScheme.background
    Column(
        Modifier.fillMaxWidth()
            .chatEdgeFade(ChatFadeEdge.Bottom, background, contentPadding = composerPadding)
            .navigationBarsPadding()
            .padding(composerPadding),
    ) {
        state.chatError?.let { Text(it.asString(), modifier = Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error) }
        state.dictation.error?.let { Text(it.asString(), modifier = Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error) }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = chatShape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            border = buttonFrameBorder(state.inputEnabled),
        ) {
            Column(Modifier.fillMaxWidth().padding(start = 10.dp, top = 4.dp, end = 8.dp, bottom = 8.dp)) {
                if (attachments.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(attachments, key = { it.path }) { image ->
                            Column {
                                ChatImagePreview(image, Modifier.size(96.dp), backgroundColor = MaterialTheme.colorScheme.surfaceContainer)
                                AppOutlinedButton(onClick = { onRemoveAttachment(image) }) { Text(stringResource(R.string.common_remove)) }
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    BasicTextField(
                        value = editorValue,
                        onValueChange = onEditorValueChange,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 26.dp, max = 120.dp).onPreviewKeyEvent { event ->
                            if ((event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.isShiftPressed) {
                                if (event.type == KeyEventType.KeyDown) onSendPrompt()
                                true
                            } else false
                        },
                        textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontFamily = FontFamily.Default, fontSize = 16.sp, lineHeight = 24.sp),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        enabled = state.inputEnabled,
                        maxLines = 5,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSendPrompt() }),
                        decorationBox = { inner ->
                            Box {
                                if (editorValue.text.isEmpty()) Text(stringResource(R.string.chat_message_placeholder), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp, fontFamily = FontFamily.Default)
                                inner()
                            }
                        },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    ComposerStatusPill(
                        isImporting = isImporting,
                        statusMessage = state.statusMessage,
                        modifier = Modifier.weight(1f).padding(end = 10.dp),
                    )
                    AnimatedVisibility(
                        visible = state.showSteer,
                        enter = fadeIn(tween(150)) + expandHorizontally(tween(150)),
                        exit = fadeOut(tween(120)) + shrinkHorizontally(tween(120)),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AppOutlinedButton(onClick = onSteer, enabled = steerEnabled) { Text(stringResource(R.string.chat_steer)) }
                            Spacer(Modifier.width(4.dp))
                        }
                    }
                    attachmentMenu()
                    Spacer(Modifier.width(4.dp))
                    DictationButton(
                        state = state.dictation,
                        enabled = dictationEnabled,
                        onToggle = onToggleDictation,
                        onCancel = onCancelDictation,
                    )
                    Spacer(Modifier.width(15.dp))
                    FilledIconButton(onClick = onSendPrompt, enabled = sendEnabled, shape = chatShape, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.chat_send), modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

private data class ComposerStatus(
    val label: String,
    val contentDescription: String? = null,
    val testTag: String = "content-reload-progress",
)

@Composable
private fun activeComposerStatus(isImporting: Boolean, statusMessage: String?): ComposerStatus? = when {
    isImporting -> ComposerStatus(label = stringResource(R.string.chat_importing))
    statusMessage != null -> ComposerStatus(
        label = statusMessage,
        contentDescription = stringResource(R.string.chat_status_content_description, BuildConfig.APP_NAME, statusMessage),
        testTag = "chat-working-status",
    )
    else -> null
}

@Composable
private fun ComposerStatusPill(
    isImporting: Boolean,
    statusMessage: String?,
    modifier: Modifier = Modifier,
) {
    val activeStatus = activeComposerStatus(isImporting, statusMessage)
    var renderedStatus by remember { mutableStateOf(activeStatus) }
    if (activeStatus != null) renderedStatus = activeStatus
    ComposerStatusPillBox(activeStatus != null, activeStatus ?: renderedStatus, modifier)
}

@Composable
private fun ComposerStatusPillBox(
    loading: Boolean,
    displayed: ComposerStatus?,
    modifier: Modifier,
) {
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        LoadingPill(
            loading = loading,
            label = displayed?.label.orEmpty(),
            labelContentDescription = displayed?.contentDescription,
            testTag = displayed?.testTag ?: "chat-working-status",
        )
    }
}

data class ChatDraftPrompt(val text: String = "", val selection: TextRange = TextRange.Zero)

private fun canJoinAfter(char: Char?): Boolean =
    char != null && !char.isWhitespace() && char !in "([{"

private fun canJoinBefore(char: Char?): Boolean =
    char != null && !char.isWhitespace() && char !in ".,!?;:)]}"

private fun needsDictationSpace(left: Char?, right: Char?): Boolean =
    canJoinAfter(left) && canJoinBefore(right)

fun ChatDraftPrompt.insertDictation(transcript: String): ChatDraftPrompt {
    val before = text.substring(0, selection.min)
    val after = text.substring(selection.max)
    val leading = if (needsDictationSpace(before.lastOrNull(), transcript.firstOrNull())) " " else ""
    val trailing = if (needsDictationSpace(transcript.lastOrNull(), after.firstOrNull())) " " else ""
    return ChatDraftPrompt(
        text = before + leading + transcript + trailing + after,
        selection = TextRange(before.length + leading.length + transcript.length),
    )
}
