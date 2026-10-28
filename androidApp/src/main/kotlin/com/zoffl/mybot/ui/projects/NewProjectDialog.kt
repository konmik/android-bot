package com.zoffl.mybot.ui.projects

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.projects.CreateProject
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.Destination
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.koin.compose.koinInject

@Composable
internal fun NewProjectDialog(create: CreateProject, onCreated: (Destination.Chat) -> Unit, onCancel: () -> Unit,
    service: AppStateService = koinInject(),
    model: NewProjectViewModel = viewModel { NewProjectViewModel(createSavedStateHandle(), service) }) {
    val ui by model.state.collectAsState()
    val appState by model.appState.collectAsState()
    val saving = appState.changingProject
    Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh, tonalElevation = 6.dp) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("New project", style = MaterialTheme.typography.headlineSmall)
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(ui.projectName, model::editProjectName, label = { Text("Project name") },
                    singleLine = true, enabled = !saving, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(ui.projectFolder, model::editProjectFolder, label = { Text("Folder name") },
                    singleLine = true, enabled = !saving, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text("Created in the app\u2019s projects folder.") })
                ui.projectError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onCancel, enabled = !saving) { Text("Cancel") }
                TextButton(onClick = { model.create(create, onCreated) }, enabled = !saving && ui.canCreateProject) { Text("Create") }
            }
        }
    }
}
