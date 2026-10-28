package com.zoffl.mybot.ui.projects

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

internal fun interface ProjectCreationRequest {
    operator fun invoke(name: String, folder: String)
}

@Composable
internal fun NewProjectDialog(
    name: String,
    folder: String,
    canCreate: Boolean,
    onNameChange: (String) -> Unit,
    onFolderChange: (String) -> Unit,
    saving: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onCreate: ProjectCreationRequest,
) {
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("New project") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, onNameChange, label = { Text("Project name") }, singleLine = true, enabled = !saving)
                OutlinedTextField(folder, onFolderChange, label = { Text("Folder name") }, singleLine = true,
                    enabled = !saving, supportingText = { Text("Created in the app’s projects folder.") })
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onCreate(name, folder) }, enabled = !saving && canCreate) {
                Text("Create")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("Cancel") } },
    )
}
