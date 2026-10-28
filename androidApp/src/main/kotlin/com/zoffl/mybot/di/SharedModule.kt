package com.zoffl.mybot.di

import android.app.Application
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.backup.SessionBackup
import com.zoffl.mybot.chat.ConversationOrigin
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.notifications.UserNotifications
import com.zoffl.mybot.projects.ConversationSessionFactory
import com.zoffl.mybot.projects.DeleteScheduledDirectory
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.projects.ProjectStore
import com.zoffl.mybot.projects.RuntimeRetention
import com.zoffl.mybot.projects.SessionIdleWaiter
import com.zoffl.mybot.runtime.AgentEnvironment
import com.zoffl.mybot.runtime.AgentRuntime
import com.zoffl.mybot.runtime.AgentRuntimeFactory
import com.zoffl.mybot.schedule.ScheduleTasks
import com.zoffl.mybot.schedule.ScheduledPromptRunner
import com.zoffl.mybot.settings.BackupSettings
import com.zoffl.mybot.settings.ProviderClientContext
import com.zoffl.mybot.settings.ProviderConnectionFactory
import com.zoffl.mybot.settings.ProviderModelsClient
import com.zoffl.mybot.settings.ProviderSettings
import com.zoffl.mybot.settings.ScreenCredentials
import com.zoffl.mybot.settings.ScreenUnlock
import java.io.File
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds
import org.koin.core.Koin
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun sharedModule(koin: Koin) = module {
    singleOf(::createAppStateService)
    singleOf(::createStorage)
    singleOf(::createProviderSettings)
    singleOf(::createRuntimeFactory)
    singleOf(::AgentEnvironment)
    singleOf(::createProjectStore)
    singleOf(::createBackupSettings)
    singleOf(::SessionBackup)
    singleOf(::createScreenUnlock)
    singleOf(::createScreenCredentials)
    singleOf(::UserNotifications)
    singleOf(::createRuntimeRetention)
    singleOf(::createSessionIdleWaiter)
    singleOf(::createConversationSessionFactory)
    singleOf(koin::createDeleteScheduledDirectory)
    singleOf(::createProjectSessions)
    singleOf(koin::createScheduledPromptRunner)
    singleOf(::createScheduleTasks)
    singleOf(::createProviderConnectionFactory)
    factory { (context: ProviderClientContext) -> ProviderModelsClient(context.current, openConnection = get()) }
}

private fun createAppStateService() = AppStateService()

private fun createStorage(app: Application) = AgentEnvironment.Storage(app.filesDir)

private fun createProviderSettings(app: Application) = ProviderSettings(File(app.filesDir, "pi/agent"))

private fun createRuntimeFactory() = AgentRuntimeFactory(::AgentRuntime)

private fun createProjectStore(app: Application, storage: AgentEnvironment.Storage) =
    ProjectStore(app, "linux-projects", storage)

private fun createBackupSettings(app: Application) = BackupSettings(app.noBackupFilesDir)

private fun createScreenUnlock() = ScreenUnlock(HiddenApps::unlockScreen)

private fun createScreenCredentials(app: Application, unlock: ScreenUnlock) =
    ScreenCredentials(app, unlock = unlock)

private fun createRuntimeRetention(environment: AgentEnvironment) = RuntimeRetention { environment.retain() }

private fun createSessionIdleWaiter() = SessionIdleWaiter { millis -> delay(millis.milliseconds) }

private fun createConversationSessionFactory(environment: AgentEnvironment) =
    ConversationSessionFactory { directory, id, cwd ->
        val origin = if (cwd == "/workspace") ConversationOrigin.OpenChat else ConversationOrigin.Bot
        ConversationSession(origin) { owner -> environment.open(directory, id, owner, cwd) }
    }

private fun Koin.createDeleteScheduledDirectory() =
    DeleteScheduledDirectory { cwd -> get<ScheduleTasks>().deleteForDirectory(cwd) }

private fun createProjectSessions(
    environment: AgentEnvironment,
    store: ProjectStore,
    deleteScheduledDirectory: DeleteScheduledDirectory,
    retainRuntime: RuntimeRetention,
    createSession: ConversationSessionFactory,
    waitForIdle: SessionIdleWaiter,
) = ProjectSessions(environment, store, deleteScheduledDirectory,
    retainRuntime = retainRuntime, createSession = createSession, waitForIdle = waitForIdle)
    .also(DeviceControl::bindProjects)

private fun Koin.createScheduledPromptRunner() =
    ScheduledPromptRunner { cwd, prompt, dispatch -> get<ProjectSessions>().run(cwd, prompt, dispatch) }

private fun createScheduleTasks(app: Application, environment: AgentEnvironment, runPi: ScheduledPromptRunner) =
    ScheduleTasks(app, environment, runPi = runPi)

private fun createProviderConnectionFactory(environment: AgentEnvironment) =
    ProviderConnectionFactory { id, owner, cwd -> environment.openSettings(id, owner, cwd) }
