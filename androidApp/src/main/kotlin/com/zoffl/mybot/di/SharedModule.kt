package com.zoffl.mybot.di

import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.readiness.SetupReadiness

import android.app.Application
import com.jcraft.jsch.JSch
import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupFiles
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.chat.ConversationSessionFactory
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AndroidProcessGroups
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.stateful.projects.ProjectManager
import com.zoffl.mybot.gateway.backup.ProjectBackup
import com.zoffl.mybot.gateway.settings.ScreenUnlockService
import com.zoffl.mybot.gateway.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.stateful.settings.ProviderWorker
import com.zoffl.mybot.stateful.projects.CreateProject
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.gateway.settings.ProviderIdleTimeout
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms

fun sharedModule() = module {
    includes(coroutineModule())
    singleOf(::AppVisibility)
    singleOf(::AgentStorage)
    singleOf(::AgentInstaller)
    singleOf(::AndroidProcessGroups)
    singleOf(::LinuxProcesses)
    singleOf(::AgentHostGateway)
    singleOf(::ChatIdentityStore)
    singleOf(::ProjectStore)
    singleOf<BackupSettings, Application, CoroutineDispatcher>(::BackupSettings)
    singleOf(::SearchEngineCatalogue)
    singleOf(::StoredWebSearch)
    singleOf(::JSch)
    singleOf(::BackupArchive)
    singleOf(::BackupFiles)
    singleOf(::BackupSftp)
    singleOf(::ScreenCredentials)
    singleOf(::ScreenStatus)
    singleOf(::ScreenUnlockService)
    singleOf(::UserNotifications)
    singleOf(::StoredProjectRepository)
    singleOf(::ConversationSessionFactory)
    singleOf(::ProjectSessionRegistry)
    singleOf(::ProjectChats)
    singleOf(::ProjectManager)
    singleOf(::CreateProject)
    singleOf(::ProjectBackup)
    singleOf(::AndroidScheduleAlarms)
    singleOf(::ScheduleTasks)
    singleOf(::ProviderCatalogRepository)
    singleOf(::ProviderHostGateway)
    singleOf(::ProviderIdleTimeout)
    singleOf(::ProviderWorker)
    singleOf(::ProviderCatalogCommands)
    singleOf(::ProviderModelsClient)
    singleOf(::AppPermissions)
    singleOf(::SetupReadiness)
}
