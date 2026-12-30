package com.zoffl.android.bot

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.android.bot.fixtures.fixtureChat
import com.zoffl.android.bot.fixtures.mockProjects
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState

import androidx.compose.material3.MaterialTheme
import com.zoffl.android.bot.ui.theme.systemColorScheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.gateway.chat.CameraCaptures
import com.zoffl.android.bot.di.ChatImageLoader
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.ui.chat.ChatContent
import com.zoffl.android.bot.ui.chat.ChatUiState
import com.zoffl.android.bot.ui.chat.LocalChatImageLoader
import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.compose.koinInject
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.gateway.device.PreviewSurfaceGateway
import com.zoffl.android.bot.stateful.device.VirtualScreenPreview
import com.zoffl.android.bot.ui.chat.ChatViewModel
import com.zoffl.android.bot.stateful.chat.mockChatActions
import androidx.lifecycle.createSavedStateHandle
import androidx.compose.runtime.rememberUpdatedState
import com.zoffl.android.bot.gateway.links.AndroidLinkLauncher
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.chat.data

class ChatFixtureViewModel(initial: TestComponentState) : ViewModel() {
    val service = TestComponents(initial)
}

@Composable
fun ChatTestScreen(
    state: ChatState,
    onSend: (String) -> Unit,
    onBack: () -> Unit = {},
    scheduledRuns: Int = 0,
    projectName: String? = null,
    attachmentSessionId: String = "fixture",
    sessionSuspended: Boolean = false,
    onLoadOlder: () -> Unit = {},
    onSendImages: (suspend (String, List<ChatImage>) -> Boolean)? = null,
    onSteer: suspend (ChatPrompt) -> Boolean = { false },
    onStop: suspend () -> Boolean = { false },
    onClear: suspend () -> Boolean = { false },
    rejectedPrompts: Flow<ChatPrompt>? = null,
    virtualScreenPreview: VirtualScreenPreview? = null,
    previewSurface: PreviewSurfaceGateway? = null,
) {
    val cwd = state.data.cwd ?: if (projectName == null) "/workspace" else "/projects/test"
    val projects = projectName?.let { ProjectsState(listOf(Project(it, cwd.removePrefix("/projects/")))) } ?: ProjectsState()
    val app = TestComponentState(searchSettings = fixtureSearch("fixture"), chat = state.withData(state.data.copy(cwd = cwd)),
        projects = projects,
        providers = fixtureProvider(authenticatedModelCatalog()), device = fixtureDevice(true),
        credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)))
    val fixture = viewModel<ChatFixtureViewModel> { ChatFixtureViewModel(app) }
    val service = fixture.service
    SideEffect {
        service.update { app }
        service.updateSession(cwd, sessionSuspended, scheduledRuns)
    }
    val currentSend by rememberUpdatedState(onSend)
    val currentImages by rememberUpdatedState(onSendImages)
    val currentOlder by rememberUpdatedState(onLoadOlder)
    val currentSteer by rememberUpdatedState(onSteer)
    val currentStop by rememberUpdatedState(onStop)
    val currentClear by rememberUpdatedState(onClear)
    val dictation = koinInject<Dictation>()
    val images = koinInject<StoredChatImages>()
    val cameraCaptures = koinInject<CameraCaptures>()
    val preview = virtualScreenPreview ?: koinInject<VirtualScreenPreview>()
    val surface = previewSurface ?: koinInject<PreviewSurfaceGateway>()
    val linkLauncher = koinInject<AndroidLinkLauncher>()
    val model = viewModel<ChatViewModel>(key = "chat-composer-$cwd") {
        val actions = mockChatActions({ currentSend(it) }, onSendImages?.let { { text, images -> currentImages?.invoke(text, images) ?: false } }, { currentOlder() }, { currentSteer(it) }, { currentStop() }, { currentClear() })
        val chatFlow = service.chat(cwd)
        val projectsMock: ProjectChats? = rejectedPrompts?.let { rejected ->
            val merged = combine(service.sessions, chatFlow) { s, c -> s.copy(sessions = s.sessions + (cwd to c)) }
                .stateIn(CoroutineScope(Dispatchers.Unconfined), SharingStarted.Eagerly,
                    service.sessions.value.copy(sessions = service.sessions.value.sessions + (cwd to chatFlow.value)))
            val folder = cwd.takeIf { it != "/workspace" }?.removePrefix("/projects/")
            mockProjects(merged).also { mock ->
                every { mock.rejectedPrompts } returns rejected.map { cwd to it }
                coEvery { mock.select(folder) } returns Result.Success(cwd)
                coEvery { mock.send(cwd, any()) } coAnswers { actions.send(secondArg()) }
                coEvery { mock.steer(cwd, any()) } coAnswers { actions.steer(secondArg()) }
                coEvery { mock.stop(cwd) } coAnswers { actions.stop() }
                coEvery { mock.clear(cwd) } coAnswers { actions.clear() }
                coEvery { mock.loadOlder(cwd) } coAnswers { actions.loadOlder() }
            }
        }
        fixtureChat(createSavedStateHandle(), cwd, service.sessions,
            actions, Result.Success(chatFlow), dictation,
            { images.import(attachmentSessionId, it) }, cameraCaptures, openingProjects = projectsMock, virtualScreenPreview = preview, previewSurface = surface, linkLauncher = linkLauncher)
    }
    val uiState by model.state.collectAsState()
    val imageLoader = koinInject<ChatImageLoader>()
    CompositionLocalProvider(LocalChatImageLoader provides imageLoader.imageLoader()) {
        MaterialTheme(colorScheme = systemColorScheme()) {
            (uiState as? ChatUiState.Conversation)?.let { ChatContent(state = it, onBack = onBack, chatModel = model) }
        }
    }
}
