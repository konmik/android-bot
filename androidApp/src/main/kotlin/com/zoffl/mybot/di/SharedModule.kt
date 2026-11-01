package com.zoffl.mybot.di

import com.zoffl.mybot.stateful.readiness.SetupReadiness
import java.io.BufferedReader
import com.zoffl.mybot.util.map

import android.app.Application
import com.zoffl.mybot.gateway.backup.SessionBackup
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.stateful.device.DeviceControl
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import com.zoffl.mybot.stateful.projects.DeleteScheduledDirectory
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.projects.RuntimeRetention
import com.zoffl.mybot.stateful.projects.SessionIdleWaiter
import com.zoffl.mybot.gateway.runtime.AgentEnvironment
import com.zoffl.mybot.gateway.runtime.AgentRuntime
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.AgentRuntimeFactory
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentRuntimePool
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.stateful.projects.ProjectRepository
import com.zoffl.mybot.stateful.projects.ProjectManager
import com.zoffl.mybot.service.projects.ProjectCommands
import com.zoffl.mybot.stateful.projects.runScheduledPrompt
import com.zoffl.mybot.gateway.backup.ProjectBackup
import com.zoffl.mybot.gateway.settings.ScreenUnlockService
import com.zoffl.mybot.gateway.settings.screenUnlocked
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.ScheduledPromptRunner
import com.zoffl.mybot.gateway.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.ProviderConnectionFactory
import com.zoffl.mybot.gateway.settings.ProviderSettings
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.stateful.settings.ScreenUnlock
import com.zoffl.mybot.gateway.search.SearchProcessLauncher
import com.zoffl.mybot.gateway.search.executeSearch
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.stateful.search.WebSearch
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import com.zoffl.mybot.stateful.settings.ProviderSession
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.stateful.settings.ProviderWorker
import com.zoffl.mybot.stateful.settings.ProviderEventReader
import com.zoffl.mybot.stateful.settings.readProviderEvents
import com.zoffl.mybot.stateful.projects.CreateProject
import com.zoffl.mybot.gateway.settings.BackupConnectionStore
import com.zoffl.mybot.gateway.backup.BackupTransfer
import com.zoffl.mybot.stateful.settings.ScreenCredentialSettings
import com.zoffl.mybot.ui.chat.ChatRouteRegistry
import com.zoffl.mybot.stateful.chat.ChatProjects

fun sharedModule() = module {
    includes(coroutineModule())
    singleOf(::createStorage)
    singleOf(::createProviderSettings)
    singleOf(::AgentRuntimeReservations)
    singleOf(::createRuntimeFactory)
    singleOf(::AgentInstaller)
    singleOf(::AgentProcessLauncher)
    singleOf(::AgentRuntimePool)
    singleOf(::ChatIdentityStore)
    singleOf(::AgentEnvironment)
    singleOf(::createProjectStore)
    singleOf(::createBackupSettings)
    singleOf(::createBackupConnectionStore)
    singleOf(::createWebSearch)
    singleOf(::SessionBackup)
    singleOf(::createScreenUnlock)
    singleOf(::createScreenCredentials)
    singleOf(::createScreenCredentialSettings)
    singleOf(::createScreenUnlockService)
    singleOf(::UserNotifications)
    singleOf(::createRuntimeRetention)
    singleOf(::createSessionIdleWaiter)
    singleOf(::createConversationSessionFactory)
    singleOf(::createDeleteScheduledDirectory)
    singleOf(::ProjectRepository)
    singleOf(::createProjectSessionRegistry)
    singleOf(::createProjectChats)
    singleOf(::createChatProjects)
    singleOf(::ChatRouteRegistry)
    singleOf(::ProjectManager)
    singleOf(::createProjectCreator)
    singleOf(::ProjectCommands)
    singleOf(::ProjectBackup)
    singleOf(::createBackupTransfer)
    singleOf(::createScheduledPromptRunner)
    singleOf(::createScheduleTasks)
    singleOf(::ProviderCatalogRepository)
    singleOf(::createProviderWorker)
    singleOf(::createProviderCatalogCommands)
    singleOf(::ProviderModelsClient)
    singleOf(::createProviderSession)
    singleOf(::createSetupReadiness)
    singleOf(::createProviderConnectionFactory)
}



private fun createStorage(app: Application) = AgentStorage(app.filesDir)

private fun createProviderSettings(app: Application) = ProviderSettings(File(app.filesDir, "pi/agent"))

private fun createRuntimeFactory(reservations: AgentRuntimeReservations, deviceControl: DeviceControl) =
    AgentRuntimeFactory { child -> AgentRuntime(child, reservations, deviceControl) }

private fun createProjectStore(app: Application, storage: AgentStorage) =
    ProjectStore(app, "linux-projects", storage)

private fun createBackupSettings(app: Application, ioDispatcher: CoroutineDispatcher) = BackupSettings(app.noBackupFilesDir, ioDispatcher)

private fun createWebSearch(app: Application, launcher: AgentProcessLauncher, storage: AgentStorage, ioDispatcher: CoroutineDispatcher) = WebSearch(app.noBackupFilesDir, ioDispatcher,
    { BufferedReader(app.assets.open("search-engine-names.json").reader()).use { appJson.decodeFromString<Map<String, String>>(it.readText()) } },
    { input -> executeSearch(input, storage.temporary, ioDispatcher, SearchProcessLauncher(launcher::openShell)) })

private fun createScreenUnlock(hiddenApps: HiddenApps) = ScreenUnlock(hiddenApps::unlockScreen)

private fun createScreenCredentials(app: Application, ioDispatcher: CoroutineDispatcher) = ScreenCredentials(app, ioDispatcher = ioDispatcher)

private fun createScreenUnlockService(app: Application, credentials: ScreenCredentials, unlock: ScreenUnlock) =
    ScreenUnlockService(credentials, { screenUnlocked(app) }, unlock)

private fun createRuntimeRetention(runtimes: AgentRuntimePool) = RuntimeRetention { runtimes.retain() }

private fun createSessionIdleWaiter() = SessionIdleWaiter { millis -> delay(millis.milliseconds) }

private fun createConversationSessionFactory(environment: AgentEnvironment, deviceControl: DeviceControl, reservations: AgentRuntimeReservations, ioDispatcher: CoroutineDispatcher) =
    ConversationSessionFactory { directory, id, cwd ->
        val origin = if (cwd == "/workspace") ConversationOrigin.OpenChat else ConversationOrigin.Bot
        ConversationSession(origin, deviceControl, reservations, ioDispatcher) { owner -> environment.open(directory, id, owner, cwd) }
    }

private fun createDeleteScheduledDirectory(schedules: ScheduleTasks) =
    DeleteScheduledDirectory(schedules::deleteForDirectory)

private fun createProjectSessionRegistry(createSession: ConversationSessionFactory, waitForIdle: SessionIdleWaiter,
    ioDispatcher: CoroutineDispatcher) = ProjectSessionRegistry(createSession, waitForIdle, ioDispatcher)

private fun createProjectChats(repository: ProjectRepository, reservations: AgentRuntimeReservations,
    registry: ProjectSessionRegistry, retainRuntime: RuntimeRetention, ioDispatcher: CoroutineDispatcher) =
    ProjectChats(repository, reservations, registry, retainRuntime, ioDispatcher)

private fun createScheduledPromptRunner(sessions: ProjectChats) =
    ScheduledPromptRunner(sessions::runScheduledPrompt)

private fun createScheduleTasks(app: Application, launcher: AgentProcessLauncher, runPi: ScheduledPromptRunner, deviceControl: DeviceControl, ioDispatcher: CoroutineDispatcher) =
    ScheduleTasks(app, launcher, deviceControl = deviceControl, ioDispatcher = ioDispatcher, runPi = runPi)

private fun createProviderConnectionFactory(environment: AgentEnvironment) =
    ProviderConnectionFactory { id, owner, cwd -> environment.openSettings(id, owner, cwd) }

private fun createProviderWorker(catalogs: ProviderCatalogRepository, connectionFactory: ProviderConnectionFactory, deviceControl: DeviceControl, ioDispatcher: CoroutineDispatcher) =
    ProviderWorker(catalogs, deviceControl, ioDispatcher, connectionFactory, ProviderEventReader(::readProviderEvents))

private fun createProviderCatalogCommands(sessions: ProjectChats, worker: ProviderWorker) =
    ProviderCatalogCommands(sessions::providerContext, worker)

private fun createProviderSession(client: ProviderModelsClient): ProviderSession = client

private fun createProjectCreator(manager: ProjectManager) =
    CreateProject { name, folder -> manager.createUnselected(name, folder).map { it.id } }

private fun createBackupConnectionStore(settings: BackupSettings): BackupConnectionStore = settings

private fun createBackupTransfer(backup: ProjectBackup): BackupTransfer = backup

private fun createScreenCredentialSettings(credentials: ScreenCredentials): ScreenCredentialSettings = credentials

private fun createChatProjects(sessions: ProjectChats): ChatProjects = sessions

private fun createSetupReadiness(providers: ProviderSession, device: DeviceControl, credentials: ScreenCredentialSettings,
    search: WebSearch, dispatcher: CoroutineDispatcher) =
    SetupReadiness(providers.state, device.state, credentials.state, search.state, dispatcher)
