package com.zoffl.mybot.di

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.chat.ChatActions
import com.zoffl.mybot.chat.ChatImagePreviews
import com.zoffl.mybot.chat.ChatProjects
import com.zoffl.mybot.device.AdbSetup
import com.zoffl.mybot.monitor.SystemMonitor
import com.zoffl.mybot.settings.ProviderSessions
import com.zoffl.mybot.settings.ScreenCredentialSettings
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.adb.AdbPairingService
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

val viewModelModule = module {
    viewModelOf(::MainViewModel)
    viewModelOf(::NewProjectViewModel)
    viewModelOf(::BackupConnectionViewModel)
    viewModelOf(::DefaultModelViewModel)
    viewModelOf(::DeviceControlViewModel)
    viewModelOf(::SettingsHomeViewModel)
    viewModelOf(::ProviderDialogViewModel)
    viewModelOf(::ProvidersViewModel)
    viewModelOf(::SearchViewModel)
    viewModelOf(::SearchCatalogueViewModel)
    viewModel { AdbSetupViewModel(get(), get(), AdbSetup.enabled, AdbPairingService.status) }
    viewModel { (service: AppStateService, monitor: SystemMonitor) -> AppInformationViewModel(service, monitor) }
    viewModel { (service: AppStateService, credentials: ScreenCredentialSettings) -> ScreenCredentialViewModel(service, credentials) }
    viewModel { (destination: ProviderRoute.Selection, sessions: ProviderSessions) ->
        ProviderSelectionViewModel(sessions, destination.method)
    }
    viewModel { (destination: SettingsDestination.SearchEditor, settings: WebSearch) ->
        SearchEngineViewModel(settings, destination.engineId, destination.adding)
    }
    viewModel { (destination: ProviderRoute.Authentication, sessions: ProviderSessions, service: AppStateService, context: Context) ->
        ProviderAuthViewModel(sessions, service, AndroidProviderInteraction(context), destination.provider, destination.method, savedState = get())
    }
    viewModel { (destination: Destination.Chat, service: AppStateService, sessions: ChatProjects) ->
        ChatRouteViewModel(service, destination.projectId, sessions, get())
    }
    viewModel { (launch: ChatComposerLaunch, service: AppStateService, actions: ChatActions) ->
        ChatViewModel(get(), launch.sessionId, service, launch.projectId, actions)
    }
    viewModel { (launch: ChatImageLaunch, images: ChatImagePreviews) ->
        ChatImageViewModel(images, launch.image, launch.fullSize)
    }
    viewModel { (context: Context, session: DictationSession) -> DictationViewModel(context, session) }
}

val previewViewModelModule = module {
    viewModel { ChatViewModel(SavedStateHandle(), null, AppStateService(), actions = ChatActions({}, null, {})) }
}
