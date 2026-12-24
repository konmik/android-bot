package com.zoffl.mybot.ui.projects

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingButtonContent
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun NewProjectDialog(
    onCreated: (Destination.Chat) -> Unit,
    model: NewProjectViewModel = koinViewModel(),
) {
    val ui by model.state.collectAsState()
    var projectName by rememberSaveable { mutableStateOf("") }
    var projectFolder by rememberSaveable { mutableStateOf("") }
    var projectError by remember { mutableStateOf<UiText?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val controlsEnabled = !saving && ui is NewProjectUiState.Ready
    val canCreateProject = projectName.isNotBlank() && projectFolder.isNotBlank()

    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
    ) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.new_project_title), style = MaterialTheme.typography.headlineSmall)
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    projectName,
                    { projectName = it },
                    label = { Text(stringResource(R.string.new_project_name_label)) },
                    singleLine = true,
                    enabled = controlsEnabled,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    projectFolder,
                    { projectFolder = it; projectError = null },
                    label = { Text(stringResource(R.string.new_project_folder_label)) },
                    singleLine = true,
                    enabled = controlsEnabled,
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(stringResource(R.string.new_project_folder_supporting)) },
                )
                projectError?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                AppOutlinedButton(onClick = { if (!saving) dispatcher.onBackPressed() }, enabled = !saving) { Text(stringResource(R.string.common_cancel)) }
                AppOutlinedButton(
                    onClick = {
                        if (saving || ui !is NewProjectUiState.Ready || projectName.isBlank() || projectFolder.isBlank()) return@AppOutlinedButton
                        val name = projectName
                        val folder = projectFolder
                        saving = true
                        projectError = null
                        scope.launch {
                            try {
                                when (val result = model.create(name, folder)) {
                                    is Result.Success -> onCreated(Destination.Chat(result.value))
                                    is Result.Failure -> result.error?.let { projectError = it }
                                }
                            } finally {
                                saving = false
                            }
                        }
                    },
                    enabled = controlsEnabled && canCreateProject,
                ) { LoadingButtonContent(saving) { Text(stringResource(R.string.new_project_create)) } }
            }
        }
    }
    BackHandler(enabled = saving) { }
}
