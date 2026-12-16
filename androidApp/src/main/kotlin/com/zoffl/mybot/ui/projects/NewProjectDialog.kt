package com.zoffl.mybot.ui.projects

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingLayer
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun NewProjectDialog(
    onCreated: (Destination.Chat) -> Unit,
    onUnavailable: () -> Unit,
    model: NewProjectViewModel = koinViewModel(),
) {
    val ui by model.state.collectAsState()
    val setupRequired = ui is NewProjectUiState.SetupRequired
    var projectName by rememberSaveable { mutableStateOf("") }
    var projectFolder by rememberSaveable { mutableStateOf("") }
    var projectError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var createJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val canCreateProject = projectName.isNotBlank() && projectFolder.isNotBlank()

    LaunchedEffect(setupRequired) { if (setupRequired) createJob?.cancel() }
    LifecycleResumeEffect(setupRequired) {
        if (setupRequired) onUnavailable()
        onPauseOrDispose { }
    }
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
    ) {
        Box {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("New project", style = MaterialTheme.typography.headlineSmall)
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        projectName,
                        { projectName = it },
                        label = { Text("Project name") },
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        projectFolder,
                        { projectFolder = it; projectError = null },
                        label = { Text("Folder name") },
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth(),
                        supportingText = { Text("Created in the app's projects folder.") },
                    )
                    projectError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    AppOutlinedButton(onClick = { dispatcher.onBackPressed() }, enabled = !saving) { Text("Cancel") }
                    AppOutlinedButton(
                        onClick = {
                            if (saving || setupRequired || !canCreateProject) return@AppOutlinedButton
                            saving = true
                            projectError = null
                            createJob = scope.launch {
                                try {
                                    when (val result = model.create(projectName, projectFolder)) {
                                        is Result.Success -> onCreated(Destination.Chat(result.value))
                                        is Result.Failure -> if (result.error.isNotEmpty()) projectError = result.error
                                    }
                                } finally {
                                    saving = false
                                    createJob = null
                                }
                            }
                        },
                        enabled = !saving && canCreateProject,
                    ) { Text("Create") }
                }
            }
            LoadingLayer(saving, Modifier.fillMaxWidth().align(Alignment.TopCenter))
        }
    }
    BackHandler(enabled = saving) { }
}
