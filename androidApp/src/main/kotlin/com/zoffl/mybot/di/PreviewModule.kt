package com.zoffl.mybot.di

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.gateway.chat.ChatImages
import com.zoffl.mybot.gateway.speech.MicrophonePermission
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.chat.DictationSessions
import org.koin.core.module.dsl.viewModelOf
import com.zoffl.mybot.stateful.chat.ChatConversation
import com.zoffl.mybot.stateful.chat.ChatProjects
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.ui.chat.ChatRoute
import com.zoffl.mybot.ui.chat.ChatRouteRegistry
import com.zoffl.mybot.ui.chat.ChatRouteState
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun previewViewModelModule() = module {
    viewModelOf(::createPreviewChatViewModel)
    singleOf(::previewReadiness)
    singleOf(::previewProjects)
    singleOf(::previewRoutes)
}

private fun previewReadiness(): SetupReadiness = object : SetupReadiness {
    override val state: StateFlow<SetupStatus> = MutableStateFlow(SetupPartial(Readiness.Loading, Readiness.NotSetUp, Readiness.Loading, Readiness.Loading))
    override fun canProceed() = false
    override suspend fun awaitReady() = Unit
}

private fun previewProjects(): ChatProjects = object : ChatProjects {
    override val state = MutableStateFlow(ProjectChatsState())
    override suspend fun select(projectId: String?) = Result.Success(Unit)
    override fun context(id: String): Result<ChatConversation, String> = Result.Success(object : ChatConversation {
        override val state = MutableStateFlow(ProjectSessionState(id, "/workspace"))
        override fun acceptsImages() = false
        override suspend fun send(prompt: ChatPrompt) = false
        override suspend fun loadOlder() = Unit
    })
}

private fun previewRoutes() = ChatRouteRegistry().apply {
    create("preview", CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
        object : ChatRoute {
            override val state = MutableStateFlow(ChatRouteState(loading = false, routeId = "preview"))
            override fun resume() = Unit
        }
    }.resume()
}
private fun createPreviewChatViewModel(projects: ChatProjects, readiness: SetupReadiness, routes: ChatRouteRegistry,
    dictations: DictationSessions, microphone: MicrophonePermission, images: ChatImages) =
    ChatViewModel(SavedStateHandle(mapOf("session-id" to "preview", "route-id" to "preview")),
        projects, readiness, routes, dictations, microphone, images)
