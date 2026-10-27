package com.zoffl.mybot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.SendChatImages
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.chat.ChatScreen

internal class ChatFixtureViewModel(initial: AppState) : ViewModel() {
    val service = AppStateService(initial)
}

@Composable
internal fun ChatTestScreen(
    state: ChatState,
    onSend: (String) -> Unit,
    onBack: () -> Unit = {},
    notice: String? = null,
    projectName: String? = null,
    sessionId: String? = null,
    onClear: () -> Unit = {},
    changingProject: Boolean = false,
    appName: String = "Assistant",
    onLoadOlder: () -> Unit = {},
    onSendImages: SendChatImages? = null,
) {
    val projectId = projectName?.let { "test-project" }
    val projects = projectName?.let { ProjectsState(listOf(Project("test-project", it, "test", sessionId))) } ?: ProjectsState()
    val app = AppState(chat = if (sessionId != null) state.copy(sessionId = sessionId) else state,
        projects = projects, notice = notice, changingProject = changingProject, appName = appName,
        canSendImages = onSendImages != null,
        modelReadiness = com.zoffl.mybot.ui.ModelReadiness.Ready, deviceControlConnected = true,
        credentialStatus = com.zoffl.mybot.settings.CredentialStatus.Stored(com.zoffl.mybot.settings.CredentialKind.Pin))
    val fixture = viewModel<ChatFixtureViewModel> { ChatFixtureViewModel(app) }
    val service = fixture.service
    SideEffect {
        service.update { app }
        service.bindChatActions(com.zoffl.mybot.ui.chat.ChatActions(onSend, onSendImages, onLoadOlder))
    }
    ChatScreen(onBack = onBack, onClear = onClear,
        destination = com.zoffl.mybot.ui.Destination.Chat(projectId), appStateService = service)
}
