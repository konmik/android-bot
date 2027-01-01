package com.zoffl.android.bot.di

import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.crashlytics.CrashReporter
import com.zoffl.android.bot.gateway.backup.BackupArchive
import com.zoffl.android.bot.gateway.backup.BackupSftp
import com.zoffl.android.bot.gateway.notifications.UserNotifications
import com.zoffl.android.bot.gateway.permissions.AndroidPermissions
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.AndroidProcessGroups
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduleWakeLock
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.gateway.search.SearchEngineCatalogue
import com.zoffl.android.bot.gateway.search.SearchSettingsStore
import com.zoffl.android.bot.gateway.settings.BackupSettingsStore
import com.zoffl.android.bot.gateway.settings.DataPolicySource
import com.zoffl.android.bot.gateway.settings.LicenseCatalogue
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.gateway.settings.ScreenCredentialStore
import com.zoffl.android.bot.gateway.settings.ScreenStatus
import com.zoffl.android.bot.gateway.settings.TelemetrySettingsStore
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.backup.ProjectBackup
import com.zoffl.android.bot.stateful.permissions.AppPermissions
import com.zoffl.android.bot.stateful.permissions.PermissionGrantWorkflow
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.readiness.SetupReadiness
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.stateful.settings.TelemetrySettings
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun sharedModule() = module {
    includes(coroutineModule())
    singleOf(::AppVisibility)
    singleOf(::AppAnalytics)
    singleOf(::CrashReporter)
    singleOf(::TelemetrySettingsStore)
    singleOf(::TelemetrySettings)
    singleOf(::AgentStorage)
    singleOf(::AgentInstaller)
    singleOf(::AndroidProcessGroups)
    singleOf(::LinuxProcesses)
    singleOf(::AgentHostGateway)
    singleOf(::ProjectStore)
    singleOf(::BackupSettingsStore)
    singleOf(::BackupSettings)
    singleOf(::DataPolicySource)
    singleOf(::LicenseCatalogue)
    singleOf(::SearchEngineCatalogue)
    singleOf(::SearchSettingsStore)
    singleOf(::StoredWebSearch)
    singleOf(::BackupArchive)
    singleOf(::BackupSftp)
    singleOf(::ScreenCredentialStore)
    singleOf(::ScreenCredentials)
    singleOf(::ScreenStatus)
    singleOf(::UserNotifications)
    singleOf(::ProjectLock)
    singleOf(::ProjectSessionRegistry)
    singleOf(::ProjectChats)
    singleOf(::ProjectBackup)
    singleOf(::AndroidScheduleAlarms)
    singleOf(::ScheduleWakeLock)
    singleOf(::ScheduledTaskStore)
    singleOf(::ScheduleTasks)
    singleOf(::ProviderHostGateway)
    singleOf(::ProviderSessionCoordinator)
    singleOf(::ProviderAuthentication)
    singleOf(::ProviderModelsClient)
    singleOf(::AndroidPermissions)
    singleOf(::AppPermissions)
    singleOf(::PermissionGrantWorkflow)
    singleOf(::SetupReadiness)
}
