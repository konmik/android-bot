package com.zoffl.android.bot.ui.chat

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.AppOutlinedButton

@Composable
fun ChatDialogs(
    showClearDialog: Boolean,
    showReportDialog: Boolean,
    showReportSubmittedDialog: Boolean,
    onDismissClear: () -> Unit,
    onConfirmClear: () -> Unit,
    onDismissReport: () -> Unit,
    onSubmittedReport: () -> Unit,
    onDismissReportSubmitted: () -> Unit,
    chatModel: ChatViewModel,
) {
    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = onDismissClear,
            title = { Text(stringResource(R.string.chat_clear_confirm_title)) },
            text = { Text(stringResource(R.string.chat_clear_confirm_message)) },
            confirmButton = {
                Button(onClick = onConfirmClear) { Text(stringResource(R.string.chat_clear)) }
            },
            dismissButton = {
                AppOutlinedButton(onClick = onDismissClear) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
    if (showReportDialog) {
        ReportAiContentDialog(
            onDismiss = onDismissReport,
            onSubmitted = onSubmittedReport,
            chatModel = chatModel,
        )
    }
    if (showReportSubmittedDialog) {
        AlertDialog(
            onDismissRequest = onDismissReportSubmitted,
            title = { Text(stringResource(R.string.chat_report_dialog_title)) },
            text = { Text(stringResource(R.string.chat_report_submitted)) },
            confirmButton = {
                Button(onClick = onDismissReportSubmitted) {
                    Text(stringResource(R.string.common_ok))
                }
            },
        )
    }
}
