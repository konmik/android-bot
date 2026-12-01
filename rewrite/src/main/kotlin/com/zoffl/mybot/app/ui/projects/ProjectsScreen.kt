package com.zoffl.mybot.app.ui.projects

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zoffl.mybot.app.R
import com.zoffl.mybot.app.stateful.ProjectsState
import com.zoffl.mybot.app.ui.chat.ChatDestination
import com.zoffl.mybot.app.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun ProjectsScreen(onOpenChat: (ChatDestination) -> Unit, viewModel: ProjectsViewModel = koinViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.projects_title),
                    modifier = Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall,
                )
                Button(onClick = { showCreateDialog = true }, enabled = state is ProjectsState.Ready) {
                    Text(stringResource(R.string.projects_new))
                }
            }
            ProjectsContent(state, onOpenChat)
        }
    }
    if (showCreateDialog) {
        var name by rememberSaveable { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var error by rememberSaveable { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        AlertDialog(
            onDismissRequest = { if (!busy) showCreateDialog = false },
            title = { Text(stringResource(R.string.projects_new)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(R.string.projects_folder_name)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        enabled = !busy,
                        isError = error != null,
                    )
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                when (val result = viewModel.createProject(name)) {
                                    is Result.Success -> showCreateDialog = false
                                    is Result.Failure -> error = result.error
                                }
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy && name.isNotBlank(),
                ) {
                    Text(stringResource(R.string.projects_create))
                }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }, enabled = !busy) {
                    Text(stringResource(R.string.projects_cancel))
                }
            },
        )
    }
}

@Composable
private fun ProjectsContent(state: ProjectsState, onOpenChat: (ChatDestination) -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (state) {
            ProjectsState.Loading -> Unit
            ProjectsState.Unavailable -> Text(stringResource(R.string.projects_unavailable))
            is ProjectsState.Ready -> if (state.projects.isEmpty()) {
                Text(stringResource(R.string.projects_empty))
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(state.projects, key = { it }) { project ->
                        ListItem(
                            headlineContent = { Text(project) },
                            modifier = Modifier.clickable { onOpenChat(ChatDestination(project)) },
                        )
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = state is ProjectsState.Loading,
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}
