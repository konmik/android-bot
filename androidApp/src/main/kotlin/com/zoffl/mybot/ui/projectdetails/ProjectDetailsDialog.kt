package com.zoffl.mybot.ui.projectdetails

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.ButtonFrameWidth
import com.zoffl.mybot.ui.components.LoadingButtonContent
import com.zoffl.mybot.ui.components.LoadingPill
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsGroup
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.viewModelArguments
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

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
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var confirmingDeleteName by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }

    fun dismissConfirmation() {
        confirmingDeleteName = null
        deleteError = null
    }

    val canDismissSheet = canDismissProjectDetailsSheet(deleting, confirmingDeleteName)

    ModalBottomSheet(
        onDismissRequest = { if (canDismissSheet) onDismiss() },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = canDismissSheet),
    ) {
        when (val current = state) {
            is ProjectDetailsUiState.Ready -> ProjectDetailsReadyContent(
                state = current,
                deleting = deleting,
                onRequestDelete = {
                    deleteError = null
                    confirmingDeleteName = current.name
                },
            )
            ProjectDetailsUiState.Missing -> ProjectDetailsMissingContent(
                activeName = confirmingDeleteName,
                onDismiss = onDismiss,
            )
        }
    }

    confirmingDeleteName?.let { projectName ->
        DeleteProjectConfirmationDialog(
            projectName = projectName,
            deleting = deleting,
            deleteError = deleteError,
            onDismiss = ::dismissConfirmation,
            onConfirm = {
                if (deleting) return@DeleteProjectConfirmationDialog
                deleting = true
                deleteError = null
                scope.launch {
                    try {
                        when (val result = model.delete()) {
                            is Result.Success -> {
                                confirmingDeleteName = null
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
private fun DeleteProjectConfirmationDialog(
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
            ProjectHeaderText(state.name, Modifier.weight(1f))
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
            val diskRows = when (val disk = state.diskUsage) {
                ProjectDiskUsageState.Loading -> formatProjectDiskRows(null)
                is ProjectDiskUsageState.Loaded -> disk.rows
            }
            for (row in diskRows) {
                SettingsRow(
                    title = stringResource(row.labelRes),
                    summary = row.value?.asString().orEmpty(),
                )
            }
        }
        Box(Modifier.fillMaxWidth()) {
            SettingsGroup {
                SettingsRow(
                    title = stringResource(R.string.project_details_next_scheduled_run),
                    summary = readingSummary(state.nextScheduledRun),
                    icon = ImageVector.vectorResource(R.drawable.ic_schedule),
                )
            }
            LoadingPill(
                state.nextScheduledRun is ProjectDetailReading.Loading,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 12.dp, end = 12.dp),
            )
        }
    }
}

@Composable
private fun ProjectDetailsMissingContent(
    activeName: String?,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (activeName != null) {
            ProjectHeaderText(activeName)
        } else {
            Text(stringResource(R.string.project_details_missing), style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AppOutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
            }
        }
    }
}

private fun canDismissProjectDetailsSheet(deleting: Boolean, confirmingDeleteName: String?): Boolean {
    if (deleting) return false
    return isNoDeleteConfirmation(confirmingDeleteName)
}

private fun isNoDeleteConfirmation(confirmingDeleteName: String?): Boolean =
    confirmingDeleteName == null

@Composable
private fun readingSummary(reading: ProjectDetailReading): String = when (reading) {
    is ProjectDetailReading.Loaded -> reading.text.asString()
    ProjectDetailReading.Loading -> ""
}

@Composable
private fun ProjectHeaderText(name: String, modifier: Modifier = Modifier) {
    Text(name, modifier = modifier, style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
}
