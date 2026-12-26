package com.zoffl.android.bot.ui.settings.schedule

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsCategory
import com.zoffl.android.bot.ui.settings.components.SettingsGroup
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun ScheduleScreen(
    onOpenHistory: () -> Unit,
    model: ScheduleViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    var retrying by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    SettingsPage(SettingsDestination.Schedule(), loading = state is ScheduleScreenState.Loading) {
        when (val current = state) {
            ScheduleScreenState.Loading -> Unit
            ScheduleScreenState.Unavailable -> ScheduleUnavailableContent(
                retrying = retrying,
                onRetry = {
                    if (!retrying) {
                        retrying = true
                        scope.launch {
                            try {
                                model.retry()
                            } finally {
                                retrying = false
                            }
                        }
                    }
                },
            )
            is ScheduleScreenState.Ready -> ScheduleReadyContent(
                state = current,
                onOpenHistory = onOpenHistory,
                onOpenAlarmSettings = { model.openAlarmSettings() },
                onCancel = model::cancel,
                onDelete = model::delete,
            )
        }
    }
}

@Composable
private fun ScheduleReadyContent(
    state: ScheduleScreenState.Ready,
    onOpenHistory: () -> Unit,
    onOpenAlarmSettings: () -> Unit,
    onCancel: suspend (String) -> Result<Unit, String>,
    onDelete: suspend (String) -> Result<Unit, String>,
) {
    var expandedTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingCancel by remember { mutableStateOf<PendingScheduleTask?>(null) }
    var pendingDelete by remember { mutableStateOf<PendingScheduleTask?>(null) }
    var submitting by remember { mutableStateOf(false) }
    var actionFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val toggleTask: (String) -> Unit = { id -> expandedTaskId = if (expandedTaskId == id) null else id }
    val requestCancel: (PendingScheduleTask) -> Unit = { task ->
        pendingCancel = task
        pendingDelete = null
        actionFailed = false
    }
    val requestDelete: (PendingScheduleTask) -> Unit = { task ->
        pendingDelete = task
        pendingCancel = null
        actionFailed = false
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(24.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        if (state.exactAlarmsMissing) {
            item(key = "exact-alarms") { SchedulePermissionBanner(onOpenSettings = onOpenAlarmSettings) }
        }
        if (state.running.isNotEmpty()) {
            item(key = "running") {
                ScheduleTaskSection(
                    title = stringResource(R.string.schedule_section_running),
                    tasks = state.running,
                    expandedTaskId = expandedTaskId,
                    onToggle = toggleTask,
                    onRequestCancel = requestCancel,
                    onRequestDelete = requestDelete,
                )
            }
        }
        if (state.upcoming.isNotEmpty()) {
            item(key = "upcoming") {
                ScheduleTaskSection(
                    title = stringResource(R.string.schedule_section_upcoming),
                    tasks = state.upcoming,
                    expandedTaskId = expandedTaskId,
                    onToggle = toggleTask,
                    onRequestCancel = requestCancel,
                    onRequestDelete = requestDelete,
                )
            }
        }
        if (state.running.isEmpty() && state.upcoming.isEmpty()) {
            item(key = "empty") { ScheduleEmptyActiveContent() }
        }
        item(key = "history") {
            ScheduleHistoryNavigationRow(
                history = state.history,
                onClick = onOpenHistory,
            )
        }
    }

    SchedulePendingDialogs(
        pendingCancel = pendingCancel,
        pendingDelete = pendingDelete,
        submitting = submitting,
        actionFailed = actionFailed,
        onDismissCancel = {
            actionFailed = false
            pendingCancel = null
        },
        onDismissDelete = {
            actionFailed = false
            pendingDelete = null
        },
        onConfirmCancel = {
            val target = pendingCancel
            if (target != null && !submitting) {
                submitting = true
                actionFailed = false
                scope.launch {
                    try {
                        when (onCancel(target.taskId)) {
                            is Result.Success -> pendingCancel = null
                            is Result.Failure -> actionFailed = true
                        }
                    } finally {
                        submitting = false
                    }
                }
            }
        },
        onConfirmDelete = {
            val target = pendingDelete
            if (target != null && !submitting) {
                submitting = true
                actionFailed = false
                scope.launch {
                    try {
                        when (onDelete(target.taskId)) {
                            is Result.Success -> pendingDelete = null
                            is Result.Failure -> actionFailed = true
                        }
                    } finally {
                        submitting = false
                    }
                }
            }
        },
    )
}

@Composable
private fun SchedulePendingDialogs(
    pendingCancel: PendingScheduleTask?,
    pendingDelete: PendingScheduleTask?,
    submitting: Boolean,
    actionFailed: Boolean,
    onDismissCancel: () -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmCancel: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    if (pendingCancel != null) {
        ScheduleConfirmDialog(
            title = stringResource(R.string.schedule_confirm_cancel_title),
            message = stringResource(R.string.schedule_confirm_cancel_message, pendingCancel.taskTitle),
            confirmLabel = stringResource(R.string.schedule_confirm_cancel_action),
            destructive = false,
            submitting = submitting,
            errorMessage = if (actionFailed) stringResource(R.string.schedule_error_cancel) else null,
            onDismiss = onDismissCancel,
            onConfirm = onConfirmCancel,
        )
    } else if (pendingDelete != null) {
        ScheduleConfirmDialog(
            title = stringResource(R.string.schedule_confirm_delete_title),
            message = stringResource(R.string.schedule_confirm_delete_message, pendingDelete.taskTitle),
            confirmLabel = stringResource(R.string.schedule_confirm_delete_action),
            destructive = true,
            submitting = submitting,
            errorMessage = if (actionFailed) stringResource(R.string.schedule_error_delete) else null,
            onDismiss = onDismissDelete,
            onConfirm = onConfirmDelete,
        )
    }
}

@Composable
private fun ScheduleTaskSection(
    title: String,
    tasks: List<ScheduleTaskItem>,
    expandedTaskId: String?,
    onToggle: (String) -> Unit,
    onRequestCancel: (PendingScheduleTask) -> Unit,
    onRequestDelete: (PendingScheduleTask) -> Unit,
) {
    SettingsCategory(title) {
        for (item in tasks) {
            key(item.id) {
                val resolvedTitle = item.title.asString()
                ScheduleTaskAccordionCard(
                    item = item,
                    expanded = expandedTaskId == item.id,
                    onToggle = { onToggle(item.id) },
                    onRequestCancel = { onRequestCancel(PendingScheduleTask(item.id, resolvedTitle)) },
                    onRequestDelete = { onRequestDelete(PendingScheduleTask(item.id, resolvedTitle)) },
                )
            }
        }
    }
}

@Composable
private fun ScheduleEmptyActiveContent() {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScheduleEmptyCard(
            title = stringResource(R.string.schedule_empty_title),
            body = stringResource(R.string.schedule_empty_body),
        )
        Text(
            stringResource(R.string.schedule_footer_note),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

@Composable
private fun ScheduleHistoryNavigationRow(
    history: ScheduleHistorySummary,
    onClick: () -> Unit,
) {
    val historyIcon = ImageVector.vectorResource(R.drawable.ic_history)
    val summary = historySummaryText(history)
    SettingsGroup {
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(4.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.size(40.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        historyIcon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.settings_schedule_history_title), style = MaterialTheme.typography.bodyLarge)
                    Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(
                    Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun historySummaryText(history: ScheduleHistorySummary): String = when {
    history.pastTaskCount == 0 && history.recentRunCount == 0 -> stringResource(R.string.schedule_history_row_empty)
    history.pastTaskCount > 0 && history.recentRunCount > 0 -> stringResource(
        R.string.schedule_history_summary_both,
        pluralStringResource(R.plurals.schedule_history_tasks_count, history.pastTaskCount, history.pastTaskCount),
        pluralStringResource(R.plurals.schedule_history_runs_count, history.recentRunCount, history.recentRunCount),
    )
    history.pastTaskCount > 0 -> pluralStringResource(
        R.plurals.schedule_history_tasks_count,
        history.pastTaskCount,
        history.pastTaskCount,
    )
    else -> pluralStringResource(
        R.plurals.schedule_history_runs_count,
        history.recentRunCount,
        history.recentRunCount,
    )
}
