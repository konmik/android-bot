package com.zoffl.mybot

import androidx.compose.runtime.getValue
import com.zoffl.mybot.fixtures.fixtureChat
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ScreenCredentialState

import androidx.compose.material3.MaterialTheme
import com.zoffl.mybot.ui.theme.systemColorScheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.gateway.chat.CachedChatImagePreviews
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.ui.chat.ChatContent
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.compose.koinInject
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.compose.ui.platform.LocalContext
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.ui.chat.DictationSessions
import com.zoffl.mybot.ui.chat.ChatRouteState
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.stateful.chat.mockChatActions
import androidx.lifecycle.createSavedStateHandle
import androidx.compose.runtime.rememberUpdatedState
import com.zoffl.mybot.stateful.settings.CredentialKind

class ChatFixtureViewModel(initial: TestComponentState) : ViewModel() {
    val service = TestComponents(initial)
    val route = MutableStateFlow(ChatRouteState(isOpeningProject = false, routeId = "fixture"))
}

@Composable
fun ChatTestScreen(
    state: ChatState,
    onSend: (String) -> Unit,
    onBack: () -> Unit = {},
    notice: String? = null,
    projectName: String? = null,
    attachmentSessionId: String = "fixture",
    changingProject: Boolean = false,
    onLoadOlder: () -> Unit = {},
    onSendImages: (suspend (String, List<ChatImage>) -> Boolean)? = null,
    onSteer: suspend (ChatPrompt) -> Boolean = { false },
    onControl: suspend (ChatControl) -> Boolean = { false },
) {
    val cwd = state.cwd ?: if (projectName == null) "/workspace" else "/projects/test"
    val projects = projectName?.let { ProjectsState(listOf(Project(it, cwd.removePrefix("/projects/")))) } ?: ProjectsState()
    val app = TestComponentState(searchSettings = fixtureSearch("fixture"), chat = state.copy(cwd = cwd),
        projects = projects,
        providers = fixtureProvider(authenticatedModelCatalog()), device = fixtureDevice(true),
        credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)))
    val fixture = viewModel<ChatFixtureViewModel> { ChatFixtureViewModel(app) }
    val service = fixture.service
    SideEffect {
        service.update { app }
        fixture.route.value = ChatRouteState(isOpeningProject = changingProject, error = notice, routeId = "fixture")
    }
    val currentSend by rememberUpdatedState(onSend)
    val currentImages by rememberUpdatedState(onSendImages)
    val currentOlder by rememberUpdatedState(onLoadOlder)
    val currentSteer by rememberUpdatedState(onSteer)
    val currentControl by rememberUpdatedState(onControl)
    val dictations = koinInject<DictationSessions>()
    val dictation = remember(cwd) { dictations.create() }
    val images = koinInject<StoredChatImages>()
    val cameraCaptures = koinInject<CameraCaptures>()
    val imagePreviews = koinInject<CachedChatImagePreviews>()
    val context = LocalContext.current.applicationContext
    val model = viewModel<ChatViewModel>(key = "chat-composer-$cwd") {
        fixtureChat(createSavedStateHandle(), cwd, service.sessions, service.readiness,
            mockChatActions({ currentSend(it) }, onSendImages?.let { { text, images -> currentImages?.invoke(text, images) ?: false } }, { currentOlder() }, { currentSteer(it) }, { currentControl(it) }), Result.Success(service.chat(cwd)), Result.Success(fixture.route), dictation,
            { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }, { images.import(attachmentSessionId, it) }, cameraCaptures, imagePreviews)
    }
    MaterialTheme(colorScheme = systemColorScheme()) {
        ChatContent(onBack = onBack, chatModel = model)
    }
}
