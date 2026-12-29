package com.zoffl.android.bot.ui.projectdetails

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.ButtonFrameWidth
import com.zoffl.android.bot.ui.components.LoadingButtonContent
import com.zoffl.android.bot.ui.components.LoadingPill
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.components.SettingsCategory
import com.zoffl.android.bot.ui.settings.components.SettingsGroup
import com.zoffl.android.bot.ui.settings.components.SettingsRow
import com.zoffl.android.bot.ui.viewModelArguments
import com.zoffl.android.bot.util.Result
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private fun shouldShowDeleteProjectDialog(
    readyState: ProjectDetailsUiState.Ready?,
    showConfirmation: Boolean,
    deleting: Boolean,
): Boolean = readyState != null && (showConfirmation || deleting)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectDetailsDialog(
    destination: Destination.ProjectDetails,
    onDismiss: () -> Unit,
    model: ProjectDetailsViewModel = koinViewModel(
        key = "project-details:${destination.projectFolder}",
        extras = viewModelArguments { putString("project-folder", destination.projectFolder) },
    ),
) {
    val state by model.state.collectAsState()
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val scope = rememberCoroutineScope()
    val readyState = state as? ProjectDetailsUiState.Ready
    var showConfirmation by rememberSaveable(destination.projectFolder, readyState != null) { mutableStateOf(false) }
    var deleting by remember(destination.projectFolder) { mutableStateOf(false) }
    var deleteError by remember(destination.projectFolder) { mutableStateOf<String?>(null) }
    val canDismissSheet = !showConfirmation && !deleting

    ModalBottomSheet(
        onDismissRequest = { if (canDismissSheet) onDismiss() },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = canDismissSheet),
    ) {
        when (val current = state) {
            ProjectDetailsUiState.Loading -> ProjectDetailsLoadingContent()
            is ProjectDetailsUiState.Ready -> ProjectDetailsReadyContent(
                state = current,
                deleting = deleting,
                onRequestDelete = {
                    if (!deleting) {
                        deleteError = null
                        showConfirmation = true
                    }
                },
            )
            ProjectDetailsUiState.Missing -> ProjectDetailsMissingContent(onDismiss = onDismiss)
            ProjectDetailsUiState.Deleted -> ProjectDetailsDeletedContent(onDismiss = onDismiss)
        }
    }

    if (shouldShowDeleteProjectDialog(readyState, showConfirmation, deleting)) {
        val project = readyState ?: return
        DeleteProjectConfirmationModal(
            projectName = project.name,
            deleting = deleting,
            deleteError = deleteError,
            onDismiss = {
                if (!deleting) {
                    deleteError = null
                    showConfirmation = false
                }
            },
            onConfirm = {
                if (deleting) return@DeleteProjectConfirmationModal
                deleting = true
                deleteError = null
                scope.launch {
                    try {
                        when (val result = model.delete()) {
                            is Result.Success -> {
                                showConfirmation = false
                                onDismiss()
                            }
                            is Result.Failure -> deleteError = result.error
                        }
                    } finally {
                        deleting = false
                    }
                }
            },
        )
    }
}

@Composable
private fun ProjectDetailsLoadingContent() {
    Box(
        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp).padding(horizontal = 24.dp, vertical = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        LoadingPill(true, containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    }
}

@Composable
private fun DeleteProjectConfirmationModal(
    projectName: String,
    deleting: Boolean,
    deleteError: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = !deleting, dismissOnClickOutside = !deleting),
        title = { Text(stringResource(R.string.project_details_delete_title, projectName)) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.project_details_delete_message))
                deleteError?.let { Text(it, modifier = Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { AppOutlinedButton(onClick = onDismiss, enabled = !deleting) { Text(stringResource(R.string.common_cancel)) } },
        confirmButton = {
            AppOutlinedButton(onClick = onConfirm, enabled = !deleting) {
                LoadingButtonContent(deleting) {
                    Text(stringResource(R.string.common_delete), color = if (!deleting) MaterialTheme.colorScheme.error else Color.Unspecified)
                }
            }
        },
    )
}

@Composable
private fun ProjectDetailsReadyContent(
    state: ProjectDetailsUiState.Ready,
    deleting: Boolean,
    onRequestDelete: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(state.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            OutlinedIconButton(
                onClick = onRequestDelete,
                enabled = !deleting,
                modifier = Modifier.size(36.dp),
                colors = IconButtonDefaults.outlinedIconButtonColors(contentColor = MaterialTheme.colorScheme.error),
                border = BorderStroke(ButtonFrameWidth, MaterialTheme.colorScheme.error.copy(alpha = 0.30f)),
            ) {
                Icon(Icons.Outlined.Delete, contentDescription = stringResource(R.string.project_details_delete_project), modifier = Modifier.size(20.dp))
            }
        }
        SettingsCategory(
            title = stringResource(R.string.project_details_disk_usage),
            loading = state.diskUsage is ProjectDiskUsageState.Loading,
        ) {
            when (val disk = state.diskUsage) {
                ProjectDiskUsageState.Loading -> {
                    SettingsRow(title = stringResource(R.string.project_details_disk_folder), summary = "")
                    SettingsRow(title = stringResource(R.string.project_details_disk_session), summary = "")
                    SettingsRow(title = stringResource(R.string.project_details_disk_images), summary = "")
                }
                is ProjectDiskUsageState.Loaded -> {
                    for ((labelRes, value) in disk.rows) {
                        SettingsRow(title = stringResource(labelRes), summary = value.asString())
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth()) {
            SettingsGroup {
                SettingsRow(
                    title = stringResource(R.string.project_details_next_scheduled_run),
                    summary = nextScheduledRunSummary(state.nextScheduledRun),
                    icon = ImageVector.vectorResource(R.drawable.ic_schedule),
                )
            }
            LoadingPill(
                state.nextScheduledRun is NextScheduledRunState.Loading,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 12.dp, end = 12.dp),
            )
        }
    }
}

@Composable
private fun ProjectDetailsMissingContent(
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.project_details_missing), style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            AppOutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
        }
    }
}

@Composable
private fun ProjectDetailsDeletedContent(
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        AppOutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
    }
}

@Composable
private fun nextScheduledRunSummary(nextScheduledRun: NextScheduledRunState): String = when (nextScheduledRun) {
    NextScheduledRunState.Loading -> ""
    NextScheduledRunState.None -> stringResource(R.string.project_details_not_scheduled)
    NextScheduledRunState.Unavailable -> stringResource(R.string.common_unavailable)
    is NextScheduledRunState.Scheduled -> formatScheduledRunInstant(
        nextScheduledRun.runAt,
        Instant.now(),
        ZoneId.systemDefault(),
        LocalLocale.current.platformLocale,
    ).asString()
}
