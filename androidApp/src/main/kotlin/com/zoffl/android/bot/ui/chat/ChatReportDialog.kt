package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.analytics.AiReportReason
import com.zoffl.android.bot.ui.components.AppOutlinedButton

private fun aiReportReasonLabel(reason: AiReportReason): Int = when (reason) {
    AiReportReason.Harmful -> R.string.chat_report_reason_harmful
    AiReportReason.Hate -> R.string.chat_report_reason_hate
    AiReportReason.Explicit -> R.string.chat_report_reason_explicit
    AiReportReason.Misleading -> R.string.chat_report_reason_misleading
    AiReportReason.Other -> R.string.chat_report_reason_other
}

@Composable
fun ReportAiContentDialog(
    onDismiss: () -> Unit,
    onSubmitted: () -> Unit,
    chatModel: ChatViewModel,
) {
    var selected by rememberSaveable { mutableStateOf(AiReportReason.Harmful) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_report_dialog_title)) },
        text = {
            Column(Modifier.selectableGroup()) {
                Text(stringResource(R.string.chat_report_dialog_message), Modifier.padding(bottom = 8.dp))
                AiReportReason.entries.forEach { reason ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = selected == reason,
                                onClick = { selected = reason },
                                role = Role.RadioButton,
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected == reason, onClick = null)
                        Text(stringResource(aiReportReasonLabel(reason)), Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                chatModel.reportAiContent(selected)
                onSubmitted()
            }) {
                Text(stringResource(R.string.chat_report_submit))
            }
        },
        dismissButton = {
            AppOutlinedButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}
