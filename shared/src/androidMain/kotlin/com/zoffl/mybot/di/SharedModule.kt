package com.zoffl.mybot.di

import android.app.Application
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
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import org.koin.plugin.module.dsl.single

internal data class ConversationSpec(
    val directory: File?,
    val id: String,
    val cwd: String,
    val origin: ConversationOrigin,
)

fun sharedModule() = module {
    single { AgentEnvironment.Storage(get<Application>().filesDir) }
    single { ProviderSettings(File(get<Application>().filesDir, "pi/agent")) }
    factory { (child: Process) -> AgentRuntime(child) }
    single { AgentRuntimeFactory { child -> get<AgentRuntime> { parametersOf(child) } } }
    single<AgentEnvironment>()
    single { ProjectStore(get(), "linux-projects", get()) }
    single { BackupSettings(get<Application>().noBackupFilesDir) }
    single<SessionBackup>()
    single { ScreenUnlock(HiddenApps::unlockScreen) }
    single { ScreenCredentials(get(), unlock = get()) }
    single<UserNotifications>()
    single {
        val environment = get<AgentEnvironment>()
        RuntimeRetention { environment.retain() }
    }
    single { SessionIdleWaiter { millis -> delay(millis) } }
    factory { (spec: ConversationSpec) ->
        val environment = get<AgentEnvironment>()
        ConversationSession(spec.origin) { owner ->
            environment.open(spec.directory, spec.id, owner, spec.cwd)
        }
    }
    single {
        ConversationSessionFactory { directory, id, cwd ->
            get<ConversationSession> { parametersOf(ConversationSpec(directory, id, cwd,
                if (cwd == "/workspace") ConversationOrigin.OpenChat else ConversationOrigin.Bot)) }
        }
    }
    single {
        DeleteScheduledDirectory { cwd -> get<ScheduleTasks>().deleteForDirectory(cwd) }
    }
    single {
        ProjectSessions(get(), get(), get(), retainRuntime = get(), createSession = get(), waitForIdle = get())
            .also(DeviceControl::bindProjects)
    }
    single {
        ScheduledPromptRunner { cwd, prompt, dispatch -> get<ProjectSessions>().run(cwd, prompt, dispatch) }
    }
    single<ScheduleTasks>()
    single {
        val environment = get<AgentEnvironment>()
        ProviderConnectionFactory { id, owner, cwd -> environment.openSettings(id, owner, cwd) }
    }
    factory { (context: ProviderClientContext) -> ProviderModelsClient(context.current, openConnection = get()) }
}
