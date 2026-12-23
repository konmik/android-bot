package com.zoffl.mybot.di

import com.zoffl.mybot.ui.main.MainViewModel
import com.zoffl.mybot.ui.projectdetails.ProjectDetailsViewModel
import com.zoffl.mybot.ui.AppViewModel
import com.zoffl.mybot.ui.projects.NewProjectViewModel
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.mybot.ui.settings.datapolicy.DataPolicyViewModel
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.mybot.ui.settings.licenses.LicensesViewModel
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.mybot.ui.settings.providers.ProviderMethodsViewModel
import com.zoffl.mybot.ui.settings.providers.ProviderSetupViewModel
import com.zoffl.mybot.ui.settings.providers.ProvidersViewModel
import com.zoffl.mybot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.mybot.ui.settings.search.SearchViewModel
import com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

fun viewModelModule() = module {
    viewModelOf(::AppViewModel)
    viewModelOf(::MainViewModel)
    viewModelOf(::ProjectDetailsViewModel)
    viewModelOf(::NewProjectViewModel)
    viewModelOf(::ChatViewModel)
    viewModelOf(::AdbSetupViewModel)
    viewModelOf(::AppInformationViewModel)
    viewModelOf(::BackupConnectionViewModel)
    viewModelOf(::DefaultModelViewModel)
    viewModelOf(::DeviceControlViewModel)
    viewModelOf(::SettingsHomeViewModel)
    viewModelOf(::DataPolicyViewModel)
    viewModelOf(::LicensesViewModel)
    viewModelOf(::ProviderAuthViewModel)
    viewModelOf(::ProvidersViewModel)
    viewModelOf(::ProviderMethodsViewModel)
    viewModelOf(::ProviderSetupViewModel)
    viewModelOf(::ProviderSelectionViewModel)
    viewModelOf(::ProviderEditorViewModel)
    viewModelOf(::ScreenCredentialViewModel)
    viewModelOf(::SearchViewModel)
    viewModelOf(::SearchCatalogueViewModel)
    viewModelOf(::SearchEngineViewModel)
}
