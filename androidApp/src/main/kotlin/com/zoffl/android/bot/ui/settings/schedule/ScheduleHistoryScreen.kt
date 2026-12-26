package com.zoffl.android.bot.ui.settings.schedule

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsCategory
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun ScheduleHistoryScreen(model: ScheduleHistoryViewModel = koinViewModel()) {
    val state by model.state.collectAsState()
    var retrying by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    SettingsPage(SettingsDestination.ScheduleHistory(), loading = state is ScheduleHistoryScreenState.Loading) {
        when (val current = state) {
            ScheduleHistoryScreenState.Loading -> Unit
            ScheduleHistoryScreenState.Unavailable -> ScheduleUnavailableContent(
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
            is ScheduleHistoryScreenState.Ready -> HistoryReadyContent(
                state = current,
                onDelete = model::delete,
            )
        }
    }
}

@Composable
private fun HistoryReadyContent(
    state: ScheduleHistoryScreenState.Ready,
    onDelete: suspend (String) -> Result<Unit, String>,
) {
    var expandedTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<PendingScheduleTask?>(null) }
    var submitting by remember { mutableStateOf(false) }
    var actionFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val toggleTask: (String) -> Unit = { id -> expandedTaskId = if (expandedTaskId == id) null else id }

    val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(24.dp),
        contentPadding = PaddingValues(bottom = 24.dp + navigationBottom),
    ) {
        if (state.pastTasks.isEmpty() && state.recentRuns.isEmpty()) {
            item(key = "empty") {
                ScheduleEmptyCard(
                    title = stringResource(R.string.schedule_history_empty_title),
                    body = stringResource(R.string.schedule_history_empty_body),
                    icon = ImageVector.vectorResource(R.drawable.ic_history),
                )
            }
        }
        if (state.pastTasks.isNotEmpty()) {
            item(key = "past-tasks") {
                PastTasksSection(
                    tasks = state.pastTasks,
                    expandedTaskId = expandedTaskId,
                    onToggle = toggleTask,
                    onRequestDelete = {
                        pendingDelete = it
                        actionFailed = false
                    },
                )
            }
        }
        if (state.recentRuns.isNotEmpty()) {
            item(key = "recent-runs") { RecentRunsSection(state.recentRuns) }
        }
    }

    val pending = pendingDelete
    if (pending != null) {
        ScheduleConfirmDialog(
            title = stringResource(R.string.schedule_confirm_delete_title),
            message = stringResource(R.string.schedule_confirm_delete_message, pending.taskTitle),
            confirmLabel = stringResource(R.string.schedule_confirm_delete_action),
            destructive = true,
            submitting = submitting,
            errorMessage = if (actionFailed) stringResource(R.string.schedule_error_delete) else null,
            onDismiss = {
                actionFailed = false
                pendingDelete = null
            },
            onConfirm = {
                if (!submitting) {
                    submitting = true
                    actionFailed = false
                    scope.launch {
                        try {
                            when (onDelete(pending.taskId)) {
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
}

@Composable
private fun PastTasksSection(
    tasks: List<ScheduleTaskItem>,
    expandedTaskId: String?,
    onToggle: (String) -> Unit,
    onRequestDelete: (PendingScheduleTask) -> Unit,
) {
    SettingsCategory(stringResource(R.string.schedule_section_past)) {
        for (item in tasks) {
            key(item.id) {
                val resolvedTitle = item.title.asString()
                ScheduleTaskAccordionCard(
                    item = item,
                    expanded = expandedTaskId == item.id,
                    onToggle = { onToggle(item.id) },
                    onRequestCancel = null,
                    onRequestDelete = { onRequestDelete(PendingScheduleTask(item.id, resolvedTitle)) },
                )
            }
        }
    }
}

@Composable
private fun RecentRunsSection(runs: List<ScheduleHistoryRunItem>) {
    val historyIcon = ImageVector.vectorResource(R.drawable.ic_history)
    SettingsCategory(stringResource(R.string.schedule_section_recent_runs)) {
        for (run in runs) {
            key(run.id) {
                RecentRunRow(run = run, icon = historyIcon)
            }
        }
    }
}

@Composable
private fun RecentRunRow(run: ScheduleHistoryRunItem, icon: ImageVector) {
    val tone = scheduleStatusTone(run.status)
    val isError = run.status == ScheduleTaskStatus.Failed || run.status == ScheduleTaskStatus.Interrupted
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(40.dp).background(tone.container, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = tone.content, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    run.taskTitle.asString(),
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    run.summary.asString(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ScheduleStatusPill(run.status)
                    run.dueAt?.let { due ->
                        Text(
                            formatScheduleInstantText(due),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
