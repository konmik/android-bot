package com.zoffl.mybot.di

import com.zoffl.mybot.ui.main.MainViewModel
import com.zoffl.mybot.ui.projects.NewProjectViewModel
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.chat.ChatRouteViewModel
import com.zoffl.mybot.ui.chat.ChatImageViewModel
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.mybot.ui.settings.providers.ProvidersViewModel
import com.zoffl.mybot.ui.settings.providers.ProviderDialogViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.mybot.ui.settings.search.SearchViewModel
import com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

fun viewModelModule() = module {
    viewModelOf(::MainViewModel)
    viewModelOf(::NewProjectViewModel)
    viewModelOf(::ChatViewModel)
    viewModelOf(::ChatRouteViewModel)
    viewModelOf(::ChatImageViewModel)
    viewModelOf(::AdbSetupViewModel)
    viewModelOf(::createAppInformationViewModel)
    viewModelOf(::BackupConnectionViewModel)
    viewModelOf(::DefaultModelViewModel)
    viewModelOf(::DeviceControlViewModel)
    viewModelOf(::SettingsHomeViewModel)
    viewModelOf(::createProviderAuthViewModel)
    viewModelOf(::ProvidersViewModel)
    viewModelOf(::ProviderDialogViewModel)
    viewModelOf(::ProviderSelectionViewModel)
    viewModelOf(::createScreenCredentialViewModel)
    viewModelOf(::SearchViewModel)
    viewModelOf(::SearchCatalogueViewModel)
    viewModelOf(::SearchEngineViewModel)
}

private fun createAppInformationViewModel(version: AndroidAppVersion, monitor: DeviceSystemMonitor) = AppInformationViewModel(version, monitor)

private fun createProviderAuthViewModel(session: ProviderModelsClient, interaction: AndroidProviderInteraction,
    savedState: SavedStateHandle) =
    ProviderAuthViewModel(session, interaction, savedState = savedState)

private fun createScreenCredentialViewModel(credentials: ScreenCredentials) = ScreenCredentialViewModel(credentials)
