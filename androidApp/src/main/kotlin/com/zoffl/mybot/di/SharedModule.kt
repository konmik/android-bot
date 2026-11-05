package com.zoffl.mybot.di

import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.readiness.SetupReadiness

import android.app.Application
import com.zoffl.mybot.gateway.backup.SessionBackup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentEnvironment
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.AgentRuntimeFactory
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentRuntimePool
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.stateful.projects.ProjectManager
import com.zoffl.mybot.service.projects.ProjectCommands
import com.zoffl.mybot.gateway.backup.ProjectBackup
import com.zoffl.mybot.gateway.settings.ScreenUnlockService
import com.zoffl.mybot.gateway.settings.BackupSettings
import com.zoffl.mybot.gateway.settings.ProviderSettings
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.stateful.settings.ProviderWorker
import com.zoffl.mybot.stateful.projects.CreateProject
import com.zoffl.mybot.ui.chat.ChatRouteRegistry
import com.zoffl.mybot.gateway.search.SearchEngineNames
import com.zoffl.mybot.gateway.search.SearchProcess
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.gateway.settings.ProviderEventReader
import com.zoffl.mybot.gateway.settings.ProviderIdleTimeout

fun sharedModule() = module {
    includes(coroutineModule())
    singleOf(::AgentStorage)
    singleOf<ProviderSettings, Application>(::ProviderSettings)
    singleOf(::AgentRuntimeReservations)
    singleOf(::AgentRuntimeFactory)
    singleOf(::AgentInstaller)
    singleOf(::AgentProcessLauncher)
    singleOf(::AgentRuntimePool)
    singleOf(::ChatIdentityStore)
    singleOf(::AgentEnvironment)
    singleOf(::ProjectStore)
    singleOf<BackupSettings, Application, CoroutineDispatcher>(::BackupSettings)
    singleOf(::SearchEngineNames)
    singleOf(::SearchProcess)
    singleOf(::StoredWebSearch)
    singleOf(::SessionBackup)
    singleOf(::ScreenCredentials)
    singleOf(::ScreenStatus)
    singleOf(::ScreenUnlockService)
    singleOf(::UserNotifications)
    singleOf(::ConversationSessionFactory)
    singleOf(::StoredProjectRepository)
    singleOf(::ProjectSessionRegistry)
    singleOf(::ProjectChats)
    singleOf(::ChatRouteRegistry)
    singleOf(::ProjectManager)
    singleOf(::CreateProject)
    singleOf(::ProjectCommands)
    singleOf(::ProjectBackup)
    singleOf<ScheduleTasks, Application, AgentProcessLauncher, AndroidDeviceControl, CoroutineDispatcher, ProjectChats>(::ScheduleTasks)
    singleOf(::ProviderCatalogRepository)
    singleOf(::ProviderEventReader)
    singleOf(::ProviderIdleTimeout)
    singleOf(::ProviderWorker)
    singleOf(::ProviderCatalogCommands)
    singleOf(::ProviderModelsClient)
    singleOf(::AppPermissions)
    singleOf(::SetupReadiness)
}
