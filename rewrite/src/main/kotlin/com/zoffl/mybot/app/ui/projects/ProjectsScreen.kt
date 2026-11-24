package com.zoffl.mybot.app.ui.projects

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zoffl.mybot.app.R
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun ProjectsScreen(viewModel: ProjectsViewModel = koinViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Text(
                text = stringResource(R.string.projects_title),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp).semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
            )
            ProjectsContent(state)
        }
    }
}

@Composable
private fun ProjectsContent(state: ProjectsState) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (state) {
            ProjectsState.Loading -> Unit
            ProjectsState.Unavailable -> Text(stringResource(R.string.projects_unavailable))
            is ProjectsState.Ready -> if (state.projects.isEmpty()) {
                Text(stringResource(R.string.projects_empty))
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(state.projects, key = { it }) { project ->
                        ListItem(headlineContent = { Text(project) })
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
