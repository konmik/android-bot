package com.zoffl.mybot.di

import com.zoffl.mybot.result.map

import android.app.Application
import com.zoffl.mybot.backup.SessionBackup
import com.zoffl.mybot.chat.ConversationOrigin
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.notifications.UserNotifications
import com.zoffl.mybot.projects.ConversationSessionFactory
import com.zoffl.mybot.projects.DeleteScheduledDirectory
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.projects.ProjectStore
import com.zoffl.mybot.projects.RuntimeRetention
import com.zoffl.mybot.projects.SessionIdleWaiter
import com.zoffl.mybot.runtime.AgentEnvironment
import com.zoffl.mybot.runtime.AgentRuntime
import com.zoffl.mybot.runtime.AgentRuntimeReservations
import com.zoffl.mybot.runtime.AgentRuntimeFactory
import com.zoffl.mybot.runtime.AgentStorage
import com.zoffl.mybot.runtime.AgentInstaller
import com.zoffl.mybot.runtime.AgentProcessLauncher
import com.zoffl.mybot.runtime.AgentRuntimePool
import com.zoffl.mybot.runtime.ChatIdentityStore
import com.zoffl.mybot.projects.ProjectRepository
import com.zoffl.mybot.projects.ProjectManager
import com.zoffl.mybot.projects.ProjectCommands
import com.zoffl.mybot.projects.ScheduledSessionRunner
import com.zoffl.mybot.backup.ProjectBackup
import com.zoffl.mybot.settings.ScreenUnlockService
import com.zoffl.mybot.settings.screenUnlocked
import com.zoffl.mybot.chat.ChatActions
import com.zoffl.mybot.chat.SendChatImages
import com.zoffl.mybot.schedule.ScheduleTasks
import com.zoffl.mybot.schedule.ScheduledPromptRunner
import com.zoffl.mybot.settings.BackupSettings
import com.zoffl.mybot.settings.ProviderConnectionFactory
import com.zoffl.mybot.settings.ProviderSettings
import com.zoffl.mybot.settings.ScreenCredentials
import com.zoffl.mybot.settings.ScreenUnlock
import com.zoffl.mybot.search.SearxngRuntime
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.search.WebSearch
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import com.zoffl.mybot.settings.ProviderSession
import com.zoffl.mybot.settings.ProviderModelsClient
import com.zoffl.mybot.settings.ProviderCatalogCommands
import com.zoffl.mybot.settings.ProviderCatalogRepository
import com.zoffl.mybot.settings.ProviderWorker
import com.zoffl.mybot.settings.ProviderInitialLoad
import com.zoffl.mybot.settings.ProviderLoginFactory
import com.zoffl.mybot.settings.ProviderLoginAttempt
import com.zoffl.mybot.settings.ProviderEventReader
import com.zoffl.mybot.settings.readProviderEvents
import com.zoffl.mybot.settings.RetryProviders
import com.zoffl.mybot.projects.CreateProject
import com.zoffl.mybot.settings.BackupConnectionStore
import com.zoffl.mybot.backup.BackupTransfer
import com.zoffl.mybot.settings.ScreenCredentialSettings
import com.zoffl.mybot.chat.ChatProjects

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
    singleOf(::SearxngRuntime)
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
    singleOf(::createProjectSessions)
    singleOf(::createChatProjects)
    singleOf(::ProjectManager)
    singleOf(::createProjectCreator)
    singleOf(::ProjectCommands)
    singleOf(::ScheduledSessionRunner)
    singleOf(::ProjectBackup)
    singleOf(::createBackupTransfer)
    singleOf(::createChatActions)
    singleOf(::createScheduledPromptRunner)
    singleOf(::createScheduleTasks)
    singleOf(::ProviderCatalogRepository)
    singleOf(::createProviderWorker)
    singleOf(::createProviderCatalogCommands)
    singleOf(::ProviderInitialLoad)
    singleOf(::ProviderModelsClient)
    singleOf(::createProviderLoginFactory)
    singleOf(::createProviderSession)
    singleOf(::createRetryProviders)
    singleOf(::createProviderConnectionFactory)
}



private fun createRetryProviders(sessions: ProviderSession) = RetryProviders { sessions.load() }

private fun createStorage(app: Application) = AgentStorage(app.filesDir)

private fun createProviderSettings(app: Application) = ProviderSettings(File(app.filesDir, "pi/agent"))

private fun createRuntimeFactory(reservations: AgentRuntimeReservations, deviceControl: DeviceControl) =
    AgentRuntimeFactory { child -> AgentRuntime(child, reservations, deviceControl) }

private fun createProjectStore(app: Application, storage: AgentStorage) =
    ProjectStore(app, "linux-projects", storage)

private fun createBackupSettings(app: Application, ioDispatcher: CoroutineDispatcher) = BackupSettings(app.noBackupFilesDir, ioDispatcher)

private fun createWebSearch(app: Application, runtime: SearxngRuntime, ioDispatcher: CoroutineDispatcher) = WebSearch(app.noBackupFilesDir, ioDispatcher,
    { app.assets.open("search-engine-names.json").bufferedReader().use { appJson.decodeFromString<Map<String, String>>(it.readText()) } }, runtime::execute)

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

private fun createProjectSessions(
    repository: ProjectRepository,
    reservations: AgentRuntimeReservations,
    retainRuntime: RuntimeRetention,
    createSession: ConversationSessionFactory,
    waitForIdle: SessionIdleWaiter,
    ioDispatcher: CoroutineDispatcher,
) = ProjectSessions(repository, reservations, retainRuntime = retainRuntime, createSession = createSession, waitForIdle = waitForIdle, dispatcher = ioDispatcher)

private fun createScheduledPromptRunner(runner: ScheduledSessionRunner) =
    ScheduledPromptRunner(runner::run)

private fun createScheduleTasks(app: Application, launcher: AgentProcessLauncher, runPi: ScheduledPromptRunner, deviceControl: DeviceControl, ioDispatcher: CoroutineDispatcher) =
    ScheduleTasks(app, launcher, deviceControl = deviceControl, ioDispatcher = ioDispatcher, runPi = runPi)

private fun createChatActions(sessions: ProjectSessions) = ChatActions(
    send = { sessions.send(it) },
    sendImages = SendChatImages { text, images -> sessions.send(text, images) },
    loadOlder = sessions::loadOlder,
)

private fun createProviderConnectionFactory(environment: AgentEnvironment) =
    ProviderConnectionFactory { id, owner, cwd -> environment.openSettings(id, owner, cwd) }

private fun createProviderWorker(catalogs: ProviderCatalogRepository, connectionFactory: ProviderConnectionFactory, deviceControl: DeviceControl, ioDispatcher: CoroutineDispatcher) =
    ProviderWorker(catalogs, deviceControl, ioDispatcher, connectionFactory, ProviderEventReader(::readProviderEvents))

private fun createProviderCatalogCommands(sessions: ProjectSessions, catalogs: ProviderCatalogRepository, worker: ProviderWorker) =
    ProviderCatalogCommands(sessions::providerContext, catalogs, worker)

private fun createProviderLoginFactory(worker: ProviderWorker, commands: ProviderCatalogCommands) =
    ProviderLoginFactory { provider, method -> ProviderLoginAttempt(worker, commands, provider, method) }

private fun createProviderSession(client: ProviderModelsClient): ProviderSession = client

private fun createProjectCreator(manager: ProjectManager) =
    CreateProject { name, folder -> manager.createUnselected(name, folder).map { it.id } }

private fun createBackupConnectionStore(settings: BackupSettings): BackupConnectionStore = settings

private fun createBackupTransfer(backup: ProjectBackup): BackupTransfer = backup

private fun createScreenCredentialSettings(credentials: ScreenCredentials): ScreenCredentialSettings = credentials

private fun createChatProjects(sessions: ProjectSessions): ChatProjects = sessions
