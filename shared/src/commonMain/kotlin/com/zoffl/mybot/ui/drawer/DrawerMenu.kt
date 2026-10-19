package com.zoffl.mybot.ui.drawer

import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.projects.ProjectsState

@Composable
internal fun DrawerMenu(
    settingsSelected: Boolean,
    onSettings: () -> Unit,
    projects: ProjectsState,
    onSelectProject: (String?) -> Unit,
    onNewProject: () -> Unit,
    enabled: Boolean,
    appName: String = "Assistant",
) {
    ModalDrawerSheet(Modifier.fillMaxHeight().verticalScroll(rememberScrollState())) {
        Text(appName, Modifier.padding(24.dp), style = MaterialTheme.typography.headlineMedium)
        NavigationDrawerItem(
            label = { Text("Chat") },
            selected = !settingsSelected && projects.selectedId == null,
            onClick = { if (enabled) onSelectProject(null) },
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        Text("Projects", Modifier.padding(24.dp, 12.dp), style = MaterialTheme.typography.titleMedium)
        projects.projects.forEach { project ->
            NavigationDrawerItem(
                label = { Text(project.name) },
                selected = !settingsSelected && projects.selectedId == project.id,
                onClick = { if (enabled) onSelectProject(project.id) },
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        TextButton(onClick = onNewProject, enabled = enabled, modifier = Modifier.padding(horizontal = 12.dp)) {
            Text("New project")
        }
        NavigationDrawerItem(
            label = { Text("Settings") },
            selected = settingsSelected,
            onClick = onSettings,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
    }
}
