package com.zoffl.mybot.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

@Composable
expect fun DictationButton(
    sessionId: String?,
    enabled: Boolean,
    onTranscript: (String) -> Unit,
    onBusy: (Boolean) -> Unit,
    onError: (String) -> Unit,
)

internal fun TextFieldValue.insertDictation(transcript: String): TextFieldValue {
    val before = text.substring(0, selection.min)
    val after = text.substring(selection.max)
    fun needsSpace(left: Char?, right: Char?): Boolean = left != null && right != null &&
        !left.isWhitespace() && !right.isWhitespace() && left !in "([{" && right !in ".,!?;:)]}"
    val leading = if (needsSpace(before.lastOrNull(), transcript.firstOrNull())) " " else ""
    val trailing = if (needsSpace(transcript.lastOrNull(), after.firstOrNull())) " " else ""
    return TextFieldValue(
        text = before + leading + transcript + trailing + after,
        selection = TextRange(before.length + leading.length + transcript.length),
    )
}
