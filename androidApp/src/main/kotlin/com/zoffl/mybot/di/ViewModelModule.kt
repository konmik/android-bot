package com.zoffl.mybot.di

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.chat.ChatActions
import com.zoffl.mybot.chat.ChatImagePreviews
import com.zoffl.mybot.chat.ChatProjects
import com.zoffl.mybot.device.AdbSetup
import com.zoffl.mybot.monitor.SystemMonitor
import com.zoffl.mybot.settings.ScreenCredentialSettings
import com.zoffl.mybot.search.WebSearch
import android.app.Application
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.projects.ProjectRepository
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.projects.ProjectSessionsState
import com.zoffl.mybot.search.SearchPreferences
import com.zoffl.mybot.settings.ProviderSession
import com.zoffl.mybot.settings.ProviderSessionState
import com.zoffl.mybot.settings.CredentialStatus
import kotlinx.coroutines.flow.MutableStateFlow
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.adb.AdbPairingState
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.mybot.ui.settings.providerauth.AndroidProviderInteraction
import com.zoffl.mybot.ui.settings.providers.ProviderDialogViewModel
import com.zoffl.mybot.ui.settings.providers.ProvidersViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.mybot.ui.settings.search.SearchViewModel
import com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.mybot.ui.projects.NewProjectViewModel
import com.zoffl.mybot.ui.main.MainViewModel
import com.zoffl.mybot.ui.chat.ChatRouteViewModel
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.chat.ChatImageViewModel
import com.zoffl.mybot.ui.chat.DictationViewModel
import com.zoffl.mybot.ui.chat.ChatComposerLaunch
import com.zoffl.mybot.ui.chat.ChatImageLaunch
import com.zoffl.mybot.ui.chat.DictationSession
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

fun viewModelModule() = module {
    viewModel { MainViewModel(get<ProjectRepository>().state, get<ProviderSession>().state,
        get<DeviceControl>().state, get<ScreenCredentialSettings>().status, get()) }
    viewModel { NewProjectViewModel(get(), get<ProviderSession>().state, get<DeviceControl>().state,
        get<ScreenCredentialSettings>().status, get<WebSearch>().state, get()) }
    viewModelOf(::BackupConnectionViewModel)
    viewModelOf(::DefaultModelViewModel)
    viewModel { DeviceControlViewModel(get<DeviceControl>().state) }
    viewModel { SettingsHomeViewModel(get(), get<DeviceControl>().state, get<ProjectSessions>().state, get(), get()) }
    viewModelOf(::ProviderDialogViewModel)
    viewModelOf(::ProvidersViewModel)
    viewModelOf(::SearchViewModel)
    viewModelOf(::SearchCatalogueViewModel)
    viewModel { AdbSetupViewModel(get(), get<DeviceControl>().state, get<AdbSetup>().state, get<AdbPairingState>().state) }
    viewModelOf(::createAppInformationViewModel)
    viewModel { ScreenCredentialViewModel(get()) }
    viewModel { (destination: ProviderRoute.Selection) ->
        ProviderSelectionViewModel(get(), destination.method)
    }
    viewModel { (destination: SettingsDestination.SearchEditor, settings: WebSearch) ->
        SearchEngineViewModel(settings, destination.engineId, destination.adding)
    }
    viewModel { (destination: ProviderRoute.Authentication, context: Context) ->
        ProviderAuthViewModel(get(), AndroidProviderInteraction(context), destination.provider, destination.method, savedState = get())
    }
    viewModel { (destination: Destination.Chat, sessions: ChatProjects) ->
        ChatRouteViewModel(get<ProviderSession>().state, get<DeviceControl>().state, get<ScreenCredentialSettings>().status,
            get<WebSearch>().state, destination.projectId, sessions, get<WebSearch>()::load, get())
    }
    viewModel { (launch: ChatComposerLaunch, actions: ChatActions) ->
        ChatViewModel(get(), launch.sessionId, get<ChatProjects>().state, get<ProviderSession>().state,
            get<DeviceControl>().state, get<ScreenCredentialSettings>().status, get<WebSearch>().state, launch.projectId, actions)
    }
    viewModel { (launch: ChatImageLaunch, images: ChatImagePreviews) ->
        ChatImageViewModel(images, launch.image, launch.fullSize)
    }
    viewModel { (context: Context, session: DictationSession) -> DictationViewModel(context, session) }
}

fun previewViewModelModule() = module {
    viewModel { ChatViewModel(SavedStateHandle(), null, MutableStateFlow(ProjectSessionsState()),
        MutableStateFlow(ProviderSessionState()), MutableStateFlow(DeviceControlState()), MutableStateFlow(CredentialStatus.Loading),
        MutableStateFlow(SearchPreferences()), actions = ChatActions({}, null, {})) }
}

private fun createAppInformationViewModel(app: Application, monitor: SystemMonitor) =
    AppInformationViewModel(app.packageManager.getPackageInfo(app.packageName, 0).versionName, monitor)
