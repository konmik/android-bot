package com.zoffl.mybot.di

import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.gateway.permissions.AndroidPermissions
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AndroidProcessGroups
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.gateway.schedule.ScheduleWakeLock
import com.zoffl.mybot.gateway.schedule.ScheduledTaskStore
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.gateway.settings.BackupSettingsStore
import com.zoffl.mybot.gateway.settings.DataPolicySource
import com.zoffl.mybot.gateway.settings.LicenseCatalogue
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.gateway.settings.ScreenCredentialStore
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.backup.ProjectBackup
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.permissions.PermissionGrantWorkflow
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun sharedModule() = module {
    includes(coroutineModule())
    singleOf(::AppVisibility)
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
