package com.zoffl.mybot.di

import android.content.Context
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.map
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ChatActions
import com.zoffl.mybot.gateway.chat.ChatImages
import com.zoffl.mybot.stateful.chat.ChatProjects
import com.zoffl.mybot.stateful.device.AdbSetup
import com.zoffl.mybot.stateful.settings.ScreenCredentialSettings
import com.zoffl.mybot.stateful.search.WebSearch
import android.app.Application
import com.zoffl.mybot.stateful.device.DeviceControl
import com.zoffl.mybot.stateful.projects.ProjectRepository
import com.zoffl.mybot.stateful.projects.ProjectSessions
import com.zoffl.mybot.stateful.projects.ProjectSessionsState
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderSession
import kotlinx.coroutines.flow.MutableStateFlow
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.stateful.device.AdbPairingState
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.ui.settings.providers.ProviderDialogViewModel
import com.zoffl.mybot.ui.settings.providers.ProvidersViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.mybot.ui.settings.search.SearchViewModel
import com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.mybot.ui.projects.NewProjectViewModel
import com.zoffl.mybot.ui.main.MainViewModel
import com.zoffl.mybot.ui.chat.ChatRoutes
import com.zoffl.mybot.ui.chat.ChatRouteState
import com.zoffl.mybot.ui.chat.ChatRouteViewModel
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.chat.ChatImageViewModel
import com.zoffl.mybot.ui.chat.ChatComposerLaunch
import com.zoffl.mybot.ui.chat.ChatImageLaunch
import com.zoffl.mybot.ui.chat.DictationSession
import org.koin.core.parameter.parametersOf
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

fun viewModelModule() = module {
    viewModel { MainViewModel(get<ProjectRepository>().state, get<ProviderSession>().state,
        get<DeviceControl>().state, get<ScreenCredentialSettings>().state, get()) }
    viewModel { NewProjectViewModel(get(), get<ProviderSession>().state, get<DeviceControl>().state,
        get<ScreenCredentialSettings>().state, get<WebSearch>().state, get()) }
    viewModelOf(::BackupConnectionViewModel)
    viewModelOf(::DefaultModelViewModel)
    viewModel { DeviceControlViewModel(get<DeviceControl>().state) }
    viewModel { SettingsHomeViewModel(get(), get<DeviceControl>().state, get<ProjectSessions>().state, get(), get()) }
    viewModelOf(::ProviderDialogViewModel)
    viewModelOf(::ProvidersViewModel)
    viewModelOf(::SearchViewModel)
    viewModelOf(::SearchCatalogueViewModel)
    viewModel { AdbSetupViewModel(get(), get<DeviceControl>().state, get<AdbSetup>().state, get<AdbPairingState>().state) }
    viewModel { AppInformationViewModel(appVersion(get()), get()) }
    viewModel { ScreenCredentialViewModel(get()) }
    viewModel { (destination: ProviderRoute.Selection) ->
        ProviderSelectionViewModel(get(), destination.method)
    }
    viewModel { (destination: SettingsDestination.SearchEditor) ->
        SearchEngineViewModel(get(), destination.engineId, destination.adding)
    }
    viewModel { (destination: ProviderRoute.Authentication) ->
        ProviderAuthViewModel(get(), AndroidProviderInteraction(get<Context>().applicationContext), destination.provider, destination.method, savedState = get())
    }
    viewModel { (destination: Destination.Chat) ->
        ChatRouteViewModel(get<ProviderSession>().state, get<DeviceControl>().state, get<ScreenCredentialSettings>().state,
            get<WebSearch>().state, destination.projectId, get<ChatProjects>(), get<WebSearch>()::load, get(), get())
    }
    viewModel { (launch: ChatComposerLaunch) ->
        ChatViewModel(get(), launch.sessionId, get<ChatProjects>().state, get<ProviderSession>().state,
            get<DeviceControl>().state, get<ScreenCredentialSettings>().state, get<WebSearch>().state, launch.projectId, createChatActions(get(), launch.sessionId), get<ProjectSessions>().context(launch.sessionId).map { it.state }, get<ChatRoutes>()[launch.routeId].map { it.state }, get(), microphonePermission(get()), get<ChatImages>()::import)
    }
    viewModel { (launch: ChatImageLaunch) ->
        ChatImageViewModel(get(), launch.image, launch.fullSize)
    }
}

fun previewViewModelModule() = module {
    viewModel { ChatViewModel(SavedStateHandle(), null, MutableStateFlow(ProjectSessionsState()),
        MutableStateFlow(Readiness.Loading), MutableStateFlow(Readiness.NotSetUp), MutableStateFlow(Readiness.Loading),
        MutableStateFlow(Readiness.Loading), actions = ChatActions({}, null, {}), chat = Result.Success(MutableStateFlow(ChatState())), route = Result.Success(MutableStateFlow(ChatRouteState(loading = false, routeId = "preview"))),
        dictation = get(), hasMicrophonePermission = microphonePermission(get()), importAttachment = get<ChatImages>()::import) }
}

private fun createChatActions(sessions: ProjectSessions, sessionId: String) = ChatActions(
    send = { sessions.send(sessionId, it) },
    sendImages = { text, images -> sessions.send(sessionId, text, images) },
    loadOlder = { sessions.loadOlder(sessionId) },
)

private fun appVersion(app: Application) = app.packageManager.getPackageInfo(app.packageName, 0).versionName

private fun microphonePermission(context: Context): () -> Boolean = {
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
