package com.zoffl.android.bot.di

import com.zoffl.android.bot.ui.main.MainViewModel
import com.zoffl.android.bot.ui.projectdetails.ProjectDetailsViewModel
import com.zoffl.android.bot.ui.AppViewModel
import com.zoffl.android.bot.ui.projects.NewProjectViewModel
import com.zoffl.android.bot.ui.chat.ChatViewModel
import com.zoffl.android.bot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.android.bot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.android.bot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.android.bot.ui.settings.datapolicy.DataPolicyViewModel
import com.zoffl.android.bot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.android.bot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.android.bot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.android.bot.ui.settings.licenses.LicensesViewModel
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.android.bot.ui.settings.providers.ProviderMethodsViewModel
import com.zoffl.android.bot.ui.settings.providers.ProviderSetupViewModel
import com.zoffl.android.bot.ui.settings.providers.ProvidersViewModel
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.android.bot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.android.bot.ui.settings.schedule.ScheduleHistoryViewModel
import com.zoffl.android.bot.ui.settings.schedule.ScheduleViewModel
import com.zoffl.android.bot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.android.bot.ui.settings.search.SearchViewModel
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineViewModel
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
    viewModelOf(::ScheduleViewModel)
    viewModelOf(::ScheduleHistoryViewModel)
    viewModelOf(::ScreenCredentialViewModel)
    viewModelOf(::SearchViewModel)
    viewModelOf(::SearchCatalogueViewModel)
    viewModelOf(::SearchEngineViewModel)
}
