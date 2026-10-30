package com.zoffl.mybot.ui

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.LifecycleStartEffect
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.settings.ProviderModelsClient
import org.koin.compose.koinInject

@Composable
fun RuntimeVisibility(
    projects: ProjectSessions = koinInject(),
    providers: ProviderModelsClient = koinInject(),
) {
    LifecycleStartEffect(projects, providers) {
        projects.setUiVisible(true)
        providers.setUiVisible(true)
        onStopOrDispose {
            projects.setUiVisible(false)
            providers.setUiVisible(false)
        }
    }
}
