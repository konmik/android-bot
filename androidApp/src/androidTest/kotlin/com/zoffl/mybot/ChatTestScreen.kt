package com.zoffl.mybot

import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.search.SearchPreferences

import androidx.compose.material3.MaterialTheme
import com.zoffl.mybot.ui.theme.systemColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.gateway.chat.ChatImages
import com.zoffl.mybot.stateful.chat.SendChatImages
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.ui.chat.ChatContent
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.compose.koinInject
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.compose.ui.platform.LocalContext
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.ui.chat.DictationSession
import com.zoffl.mybot.ui.chat.ChatRouteState
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.stateful.chat.ChatActions
import androidx.lifecycle.createSavedStateHandle
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.CredentialKind

class ChatFixtureViewModel(initial: TestComponentState) : ViewModel() {
    val service = TestComponents(initial)
    val route = MutableStateFlow(ChatRouteState(loading = false, routeId = "fixture"))
}

@Composable
fun ChatTestScreen(
    state: ChatState,
    onSend: (String) -> Unit,
    onBack: () -> Unit = {},
    notice: String? = null,
    projectName: String? = null,
    sessionId: String? = null,
    onClear: () -> Unit = {},
    changingProject: Boolean = false,
    onLoadOlder: () -> Unit = {},
    onSendImages: SendChatImages? = null,
) {
    val projectId = projectName?.let { "test-project" }
    val projects = projectName?.let { ProjectsState(listOf(Project("test-project", it, "test", sessionId))) } ?: ProjectsState()
    val app = TestComponentState(searchSettings = fixtureSearch("fixture"), chat = if (sessionId != null) state.copy(sessionId = sessionId) else state,
        projects = projects,
        providers = fixtureProvider(authenticatedModelCatalog()), device = fixtureDevice(true),
        credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)))
    val fixture = viewModel<ChatFixtureViewModel> { ChatFixtureViewModel(app) }
    val service = fixture.service
    SideEffect {
        service.update { app }
        fixture.route.value = ChatRouteState(loading = changingProject, error = notice, routeId = "fixture")
    }
    val currentSend by rememberUpdatedState(onSend)
    val currentImages by rememberUpdatedState(onSendImages)
    val currentOlder by rememberUpdatedState(onLoadOlder)
    val draftSession = sessionId ?: state.sessionId
    val dictation = koinInject<DictationSession>()
    val images = koinInject<ChatImages>()
    val context = LocalContext.current.applicationContext
    val model = viewModel<ChatViewModel>(key = "chat-composer-$draftSession") {
        ChatViewModel(createSavedStateHandle(), draftSession, service.sessions, service.providers, service.device, service.credentials, service.search, projectId,
            ChatActions({ currentSend(it) }, onSendImages?.let { SendChatImages { text, images -> currentImages?.invoke(text, images) ?: false } }, { currentOlder() }), Result.Success(service.chat(draftSession)), Result.Success(fixture.route), dictation,
            { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }, images::import)
    }
    MaterialTheme(colorScheme = systemColorScheme()) {
        ChatContent(onBack = onBack, onClear = onClear, composerModel = model)
    }
}
