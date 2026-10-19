package com.zoffl.mybot.ui.main

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.projects.ProjectsState

@Composable
internal fun MainScreen(
    projects: ProjectsState,
    onOpenChat: () -> Unit,
    onSelectProject: (String) -> Unit,
    onNewProject: () -> Unit,
    onOpenMenu: () -> Unit,
    enabled: Boolean,
    notice: String?,
    appName: String,
) {
    Scaffold(
        floatingActionButton = {
            FloatingActionButton(onClick = { if (enabled) onNewProject() }) {
                Icon(Icons.Default.Add, contentDescription = "New project")
            }
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            Surface(tonalElevation = 2.dp) {
                Column(Modifier.fillMaxWidth().padding(20.dp, 16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onOpenMenu) {
                            Icon(Icons.Default.Menu, contentDescription = "Menu")
                        }
                        Text(appName, style = MaterialTheme.typography.headlineMedium)
                    }
                    notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 88.dp)) {
                item {
                    ListItem(
                        headlineContent = { Text("Open chat") },
                        modifier = Modifier.clickable(enabled = enabled, onClick = onOpenChat),
                    )
                }
                item {
                    Text("Projects", Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium)
                }
                items(projects.projects, key = { it.id }) { project ->
                    ListItem(
                        headlineContent = { Text(project.name) },
                        modifier = Modifier.clickable(enabled = enabled) { onSelectProject(project.id) },
                    )
                }
            }
        }
    }
}
