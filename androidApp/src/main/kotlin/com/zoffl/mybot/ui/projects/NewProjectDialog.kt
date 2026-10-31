package com.zoffl.mybot.ui.projects

import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.projects.CreateProject
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.Destination
import org.koin.compose.koinInject
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.zoffl.mybot.ui.components.LoadingLayer

@Composable
fun NewProjectDialog(onCreated: (Destination.Chat) -> Unit, onUnavailable: () -> Unit,
    create: CreateProject = koinInject(),
    service: AppStateService = koinInject(),
    model: NewProjectViewModel = koinViewModel(parameters = { parametersOf(service, create) })) {
    val ui by model.state.collectAsState()
    val saving = ui.saving
    LifecycleResumeEffect(ui.setupRequired) {
        if (ui.setupRequired) onUnavailable()
        onPauseOrDispose { }
    }
    LifecycleResumeEffect(ui.createdProjectId) {
        ui.createdProjectId?.let { onCreated(Destination.Chat(it)) }
        onPauseOrDispose { }
    }
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh, tonalElevation = 6.dp) {
        Box {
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
                    TextButton(onClick = { dispatcher.onBackPressed() }, enabled = !saving) { Text("Cancel") }
                    TextButton(onClick = model::create, enabled = !saving && ui.canCreateProject) { Text("Create") }
                }
            }
            LoadingLayer(saving, Modifier.matchParentSize(), backgroundColor = MaterialTheme.colorScheme.surfaceContainerHigh)
        }
    }
    BackHandler(enabled = saving) { }
}
