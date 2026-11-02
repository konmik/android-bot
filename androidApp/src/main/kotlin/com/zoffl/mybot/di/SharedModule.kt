package com.zoffl.mybot.di

import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import java.io.BufferedReader

import android.app.Application
import com.zoffl.mybot.gateway.backup.SessionBackup
import com.zoffl.mybot.gateway.device.HiddenApps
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
import com.zoffl.mybot.gateway.settings.screenUnlocked
import com.zoffl.mybot.gateway.settings.BackupSettings
import com.zoffl.mybot.gateway.settings.ProviderSettings
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.gateway.search.executeSearch
import com.zoffl.mybot.util.appJson
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.stateful.settings.ProviderWorker
import com.zoffl.mybot.stateful.settings.readProviderEvents
import com.zoffl.mybot.stateful.projects.CreateProject
import com.zoffl.mybot.ui.chat.ChatRouteRegistry

fun sharedModule() = module {
    includes(coroutineModule())
    singleOf(::createStorage)
    singleOf(::createProviderSettings)
    singleOf(::AgentRuntimeReservations)
    singleOf(::AgentRuntimeFactory)
    singleOf(::AgentInstaller)
    singleOf(::AgentProcessLauncher)
    singleOf(::AgentRuntimePool)
    singleOf(::ChatIdentityStore)
    singleOf(::AgentEnvironment)
    singleOf(::createProjectStore)
    singleOf(::createBackupSettings)
    singleOf(::createWebSearch)
    singleOf(::SessionBackup)
    singleOf(::createScreenCredentials)
    singleOf(::createScreenUnlockService)
    singleOf(::UserNotifications)
    singleOf(::ConversationSessionFactory)
    singleOf(::StoredProjectRepository)
    singleOf(::createProjectSessionRegistry)
    singleOf(::createProjectChats)
    singleOf(::ChatRouteRegistry)
    singleOf(::ProjectManager)
    singleOf(::CreateProject)
    singleOf(::ProjectCommands)
    singleOf(::ProjectBackup)
    singleOf(::createScheduleTasks)
    singleOf(::ProviderCatalogRepository)
    singleOf(::createProviderWorker)
    singleOf(::createProviderCatalogCommands)
    singleOf(::ProviderModelsClient)
    singleOf(::SetupReadiness)
}

private fun createStorage(app: Application) = AgentStorage(app.filesDir)

private fun createProviderSettings(app: Application) = ProviderSettings(File(app.filesDir, "pi/agent"))

private fun createProjectStore(app: Application, storage: AgentStorage) =
    ProjectStore(app, "linux-projects", storage)

private fun createBackupSettings(app: Application, ioDispatcher: CoroutineDispatcher) = BackupSettings(app.noBackupFilesDir, ioDispatcher)

private fun createWebSearch(app: Application, launcher: AgentProcessLauncher, storage: AgentStorage, ioDispatcher: CoroutineDispatcher): StoredWebSearch = StoredWebSearch(app.noBackupFilesDir, ioDispatcher,
    { BufferedReader(app.assets.open("search-engine-names.json").reader()).use { appJson.decodeFromString<Map<String, String>>(it.readText()) } },
    { input -> executeSearch(input, storage.temporary, ioDispatcher, launcher) })

private fun createScreenCredentials(app: Application, ioDispatcher: CoroutineDispatcher) = ScreenCredentials(app, ioDispatcher = ioDispatcher)

private fun createScreenUnlockService(app: Application, credentials: ScreenCredentials, unlock: HiddenApps) =
    ScreenUnlockService(credentials, { screenUnlocked(app) }, unlock)

private fun createProjectSessionRegistry(createSession: ConversationSessionFactory,
    ioDispatcher: CoroutineDispatcher) = ProjectSessionRegistry(createSession, ioDispatcher)

private fun createProjectChats(repository: StoredProjectRepository, reservations: AgentRuntimeReservations,
    registry: ProjectSessionRegistry, ioDispatcher: CoroutineDispatcher) =
    ProjectChats(repository, reservations, registry, ioDispatcher)

private fun createScheduleTasks(app: Application, launcher: AgentProcessLauncher, runPi: ProjectChats, deviceControl: AndroidDeviceControl, ioDispatcher: CoroutineDispatcher) =
    ScheduleTasks(app, launcher, deviceControl = deviceControl, ioDispatcher = ioDispatcher, runPi = runPi)

private fun createProviderWorker(catalogs: ProviderCatalogRepository, connectionFactory: AgentEnvironment, deviceControl: AndroidDeviceControl, ioDispatcher: CoroutineDispatcher) =
    ProviderWorker(catalogs, deviceControl, ioDispatcher, connectionFactory, ::readProviderEvents)

private fun createProviderCatalogCommands(sessions: ProjectChats, worker: ProviderWorker) =
    ProviderCatalogCommands(sessions::providerContext, worker)
