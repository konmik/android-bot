package com.zoffl.mybot.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.chat.SendChatImages
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject

@Composable
internal fun ChatRoute(
    projectId: String?,
    onSend: (String) -> Unit,
    onBack: () -> Unit,
    onClear: () -> Unit,
    onLoadOlder: () -> Unit,
    onSendImages: SendChatImages?,
    appStateService: AppStateService = koinInject(),
) {
    val appState by appStateService.state.collectAsState()
    val project = appState.projects.projects.find { it.id == projectId }
    ChatScreen(appState.chat, onSend, onBack, appState.notice, project?.name,
        project?.sessionId ?: appState.chat.sessionId, onClear, appState.changingProject,
        appState.appName, onLoadOlder, onSendImages)
}
