package com.zoffl.android.bot.ui.settings.schedule

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.LoadingButtonContent
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.components.formatScheduleInstant
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class PendingScheduleTask(
    val taskId: String,
    val taskTitle: String,
)

data class ScheduleStatusTone(
    val container: Color,
    val content: Color,
)

@Composable
fun scheduleStatusTone(status: ScheduleTaskStatus): ScheduleStatusTone {
    val scheme = MaterialTheme.colorScheme
    return when (status) {
        ScheduleTaskStatus.Scheduled -> ScheduleStatusTone(scheme.primaryContainer, scheme.onPrimaryContainer)
        ScheduleTaskStatus.Running -> ScheduleStatusTone(scheme.tertiaryContainer, scheme.onTertiaryContainer)
        ScheduleTaskStatus.Completed -> ScheduleStatusTone(scheme.secondaryContainer, scheme.onSecondaryContainer)
        ScheduleTaskStatus.Failed, ScheduleTaskStatus.Interrupted -> ScheduleStatusTone(scheme.errorContainer, scheme.onErrorContainer)
        ScheduleTaskStatus.Cancelled -> ScheduleStatusTone(scheme.surfaceContainerHighest, scheme.onSurfaceVariant)
    }
}

@Composable
fun scheduleStatusLabel(status: ScheduleTaskStatus): String = stringResource(
    when (status) {
        ScheduleTaskStatus.Running -> R.string.schedule_status_running
        ScheduleTaskStatus.Scheduled -> R.string.schedule_status_scheduled
        ScheduleTaskStatus.Failed -> R.string.schedule_status_failed
        ScheduleTaskStatus.Completed -> R.string.schedule_status_completed
        ScheduleTaskStatus.Interrupted -> R.string.schedule_status_interrupted
        ScheduleTaskStatus.Cancelled -> R.string.schedule_status_cancelled
    },
)

@Composable
fun formatScheduleInstantText(instant: Instant): String {
    val now = remember { Instant.now() }
    val zone = remember { ZoneId.systemDefault() }
    val locale = remember { Locale.getDefault() }
    return formatScheduleInstant(instant, now, zone, locale).asString()
}

@Composable
fun formatCadenceText(cadence: ScheduleCadence): String {
    val locale = remember { Locale.getDefault() }
    return when (cadence) {
        is ScheduleCadence.OneTime -> cadence.runAt?.let {
            stringResource(R.string.schedule_cadence_one_time_at, formatScheduleInstantText(it))
        } ?: stringResource(R.string.schedule_cadence_one_time)
        is ScheduleCadence.EveryMinutes -> pluralStringResource(
            R.plurals.schedule_cadence_every_minutes,
            cadence.minutes,
            cadence.minutes,
        )
        is ScheduleCadence.Hourly -> stringResource(
            R.string.schedule_cadence_hourly,
            "%02d".format(locale, cadence.minute),
        )
        is ScheduleCadence.Daily -> stringResource(
            R.string.schedule_cadence_daily,
            formatTimeOfDay(cadence.hour, cadence.minute, locale),
        )
        is ScheduleCadence.Weekdays -> stringResource(
            R.string.schedule_cadence_weekdays,
            formatTimeOfDay(cadence.hour, cadence.minute, locale),
        )
        ScheduleCadence.Repeating -> stringResource(R.string.schedule_cadence_repeating)
    }
}

private fun formatTimeOfDay(hour: Int, minute: Int, locale: Locale): String =
    LocalTime.of(hour, minute).format(DateTimeFormatter.ofPattern("HH:mm", locale))

@Composable
fun ScheduleStatusPill(status: ScheduleTaskStatus) {
    val tone = scheduleStatusTone(status)
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = tone.container,
    ) {
        Text(
            scheduleStatusLabel(status),
            style = MaterialTheme.typography.labelSmall,
            color = tone.content,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 2.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ScheduleTaskAccordionCard(
    item: ScheduleTaskItem,
    expanded: Boolean,
    onToggle: () -> Unit,
    onRequestCancel: (() -> Unit)?,
    onRequestDelete: () -> Unit,
) {
    val title = item.title.asString()
    val tone = scheduleStatusTone(item.status)
    val scheduleIcon = ImageVector.vectorResource(R.drawable.ic_schedule)
    val motion = MaterialTheme.motionScheme
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            ScheduleTaskCardHeader(
                item = item,
                title = title,
                tone = tone,
                icon = scheduleIcon,
                expanded = expanded,
                onToggle = onToggle,
            )
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(
                    animationSpec = motion.defaultSpatialSpec(),
                    expandFrom = Alignment.Top,
                ) + fadeIn(animationSpec = motion.defaultEffectsSpec()),
                exit = shrinkVertically(
                    animationSpec = motion.defaultSpatialSpec(),
                    shrinkTowards = Alignment.Top,
                ) + fadeOut(animationSpec = motion.defaultEffectsSpec()),
            ) {
                ScheduleTaskDetailsSurface(
                    item = item,
                    onRequestCancel = onRequestCancel,
                    onRequestDelete = onRequestDelete,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ScheduleTaskCardHeader(
    item: ScheduleTaskItem,
    title: String,
    tone: ScheduleStatusTone,
    icon: ImageVector,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val subtitle = scheduleCardSubtitle(item)
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "schedule-expand-chevron",
    )
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(16.dp),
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
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ScheduleStatusPill(item.status)
        }
        Icon(
            imageVector = Icons.Outlined.KeyboardArrowDown,
            contentDescription = stringResource(
                if (expanded) R.string.schedule_collapse_details else R.string.schedule_expand_details,
                title,
            ),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.graphicsLayer { rotationZ = chevronRotation },
        )
    }
}

@Composable
private fun scheduleCardSubtitle(item: ScheduleTaskItem): String {
    val nextRun = item.nextRunAt
    if (nextRun != null && item.status == ScheduleTaskStatus.Scheduled) {
        return stringResource(R.string.schedule_next_run, formatScheduleInstantText(nextRun))
    }
    return formatCadenceText(item.cadence)
}

@Composable
private fun ScheduleTaskDetailsSurface(
    item: ScheduleTaskItem,
    onRequestCancel: (() -> Unit)?,
    onRequestDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ScheduleDetailField(stringResource(R.string.schedule_detail_schedule), formatCadenceText(item.cadence))
            ScheduleDetailField(stringResource(R.string.schedule_detail_task), item.description.asString())
            item.projectName?.let { projectName ->
                ScheduleDetailField(stringResource(R.string.schedule_detail_project), projectName)
            }
            item.lastRun?.let { ScheduleLastRunField(it) }
            ScheduleTaskActionButtons(
                onRequestCancel = onRequestCancel,
                onRequestDelete = onRequestDelete,
            )
        }
    }
}

@Composable
private fun ScheduleLastRunField(lastRun: ScheduleLastRunItem) {
    val summary = lastRun.summary.asString()
    val text = lastRun.dueAt?.let { due ->
        stringResource(R.string.common_pair_dash, formatScheduleInstantText(due), summary)
    } ?: summary
    ScheduleDetailField(
        label = stringResource(R.string.schedule_detail_last_run),
        value = text,
        isError = lastRun.failed,
    )
}

@Composable
private fun ScheduleDetailField(label: String, value: String, isError: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun ScheduleTaskActionButtons(
    onRequestCancel: (() -> Unit)?,
    onRequestDelete: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (onRequestCancel != null) {
            AppOutlinedButton(onClick = onRequestCancel) {
                Text(stringResource(R.string.schedule_action_cancel))
            }
        }
        AppOutlinedButton(onClick = onRequestDelete) {
            Text(stringResource(R.string.schedule_action_delete))
        }
    }
}

@Composable
fun ScheduleConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    destructive: Boolean,
    submitting: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message, style = MaterialTheme.typography.bodyMedium)
                if (errorMessage != null) {
                    Text(
                        errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !submitting) {
                Text(stringResource(R.string.common_cancel))
            }
        },
        confirmButton = {
            TextButton(
                enabled = !submitting,
                colors = if (destructive) {
                    ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.textButtonColors()
                },
                onClick = onConfirm,
            ) {
                LoadingButtonContent(loading = submitting) {
                    Text(confirmLabel)
                }
            }
        },
    )
}

@Composable
fun SchedulePermissionBanner(onOpenSettings: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.schedule_permission_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.schedule_permission_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AppOutlinedButton(onClick = onOpenSettings) {
                Text(stringResource(R.string.schedule_permission_action))
            }
        }
    }
}

@Composable
fun ScheduleUnavailableContent(retrying: Boolean, onRetry: () -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(24.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        item(key = "unavailable") { ScheduleUnavailableBanner(retrying = retrying, onRetry = onRetry) }
    }
}

@Composable
fun ScheduleUnavailableBanner(retrying: Boolean, onRetry: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.schedule_error_load),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            AppOutlinedButton(onClick = onRetry, enabled = !retrying) {
                LoadingButtonContent(loading = retrying) {
                    Text(stringResource(R.string.schedule_retry))
                }
            }
        }
    }
}

@Composable
fun ScheduleEmptyCard(title: String, body: String) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
