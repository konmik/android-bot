package com.zoffl.android.bot.di

import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.viewmodel.MutableCreationExtras
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.stateful.backup.ProjectBackup
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.TelemetrySettings
import com.zoffl.android.bot.ui.chat.ChatUiState
import com.zoffl.android.bot.ui.chat.ChatViewModel
import com.zoffl.android.bot.ui.main.MainViewModel
import com.zoffl.android.bot.ui.projects.NewProjectUiState
import com.zoffl.android.bot.ui.projects.NewProjectViewModel
import com.zoffl.android.bot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.android.bot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.android.bot.ui.settings.home.BackupSectionState
import com.zoffl.android.bot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.android.bot.ui.settings.home.TelemetrySectionState
import com.zoffl.android.bot.ui.settings.providerselection.ProviderSelectionContent
import com.zoffl.android.bot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthStage
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.android.bot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineUiState
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.resolve
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.Koin
import org.koin.core.module.dsl.singleOf
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.viewmodel.factory.KoinViewModelFactory
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelGraphTest {
    @Test
    fun screensUseTheRegisteredServicesAndRetainTheirDraftInTheSameOwner() = runTest {
        graph { koin, owner, scope ->
            val main = model<MainViewModel>(owner, scope)
            val draft = model<NewProjectViewModel>(owner, scope)
            val device = model<DeviceControlViewModel>(owner, scope)
            val home = model<SettingsHomeViewModel>(owner, scope)
            val information = model<AppInformationViewModel>(owner, scope)
            val credential = model<ScreenCredentialViewModel>(owner, scope)
            runCurrent()

            assertSame(main, model<MainViewModel>(owner, scope))
            assertSame(credential, model<ScreenCredentialViewModel>(owner, scope))
            assertSame(device, model<DeviceControlViewModel>(owner, scope))
            assertSame(draft, model<NewProjectViewModel>(owner, scope))
            assertEquals(NewProjectUiState.SetupRequired, draft.state.value)

            val connection = BackupConnection("backup.example", "2222", "user", "secret", "/backups")
            koin.get<BackupSettings>().save(connection).assertSuccess()
            runCurrent()
            assertEquals(
                BackupSectionState.Loaded(
                    hostSummary = UiText.Literal("backup.example"),
                    backupSummary = UiText.Resource(R.string.settings_home_backup_summary_default),
                ),
                home.state.value.backup,
            )
            assertEquals(TelemetrySectionState.Loaded(enabled = true), home.state.value.telemetry)
            assertSame(koin.get<TelemetrySettings>(), koin.get<TelemetrySettings>())
            assertEquals(null, home.state.value.connections.defaultModelSummary)
            assertEquals(false, home.state.value.connections.deviceConnected)
            assertEquals(owner.packageManager.getPackageInfo(owner.packageName, 0).versionName,
                information.state.value.version?.resolve(owner))
            assertSame(koin.get<ProjectBackup>(), koin.get<ProjectBackup>())
            assertSame(koin.get<ProjectChats>(), koin.get<ProjectChats>())
            assertSame(koin.get<DeviceSocketGateway>(), koin.get<DeviceSocketGateway>())
            assertSame(koin.get<DeviceCommandHandler>(), koin.get<DeviceCommandHandler>())
            assertSame(koin.get<LinuxProcesses>(), koin.get<LinuxProcesses>())
        }
    }

    @Test
    fun navigationParametersReachTheirOwnScreensAndProjectCreationUsesTheRepository() = runTest {
        graph { koin, owner, scope ->
            val created = koin.get<ProjectChats>().create("Graph project", "graph-project").assertSuccess()
            val id = created.folder
            runCurrent()
            val project = koin.get<ProjectChats>().project(id).assertSuccess()
            assertEquals("Graph project", project.name)
            assertEquals("graph-project", project.folder)
            assertEquals(null, koin.get<ProjectChats>().state.value.projects.selectedFolder)

            val selection = model<ProviderSelectionViewModel>(owner, scope)
            assertTrue(selection.state.value.content is ProviderSelectionContent.Loading)
            val authentication = model<ProviderAuthViewModel>(owner, scope,
                bundleOf("provider" to "openai", "method" to "oauth", "finished" to true))
            assertTrue(authentication.state.value.stage is ProviderAuthStage.Finished)
            val engine = model<SearchEngineViewModel>(owner, scope, bundleOf("engine-id" to "braveapi", "adding" to true))
            runCurrent()
            val loadedEngine = engine.state.value as SearchEngineUiState.Loaded
            assertEquals("braveapi", loadedEngine.engine.id)
            assertEquals(null, loadedEngine.deleteDescription)

            val cwd = koin.get<ProjectChats>().select(id).assertSuccess()
            assertEquals("/projects/graph-project", cwd)
            val composer = model<ChatViewModel>(owner, scope, bundleOf("cwd" to cwd, "project-folder" to id))
            runCurrent()
            val conversation = composer.state.value as ChatUiState.Conversation
            assertEquals(cwd, conversation.cwd)
            assertEquals(UiText.Literal("Graph project"), conversation.topBar.title)
        }
    }

    private suspend fun TestScope.graph(action: suspend (Koin, ComponentActivity, Scope) -> Unit) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        fun testDispatcher(): CoroutineDispatcher = dispatcher
        fun testDispatchers(): AppDispatchers = mockDispatchers(dispatcher)
        Dispatchers.setMain(dispatcher)
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.cacheDir.absolutePath
        val container = koinApplication {
            androidContext(app)
            modules(sharedModule(), deviceModule(), viewModelModule(), module {
                singleOf(::testDispatcher)
                singleOf(::testDispatchers)
            })
        }
        val scope = container.koin.createScope("graph", named("graph"))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val owner = controller.get()
        try {
            action(container.koin, owner, scope)
        } finally {
            owner.viewModelStore.clear()
            container.koin.get<ProjectSessionRegistry>().unloadAll().assertSuccess()
            container.koin.get<ProviderModelsClient>().close()
            runCurrent()
            controller.pause().stop().destroy()
            scope.close()
            container.close()
            Dispatchers.resetMain()
        }
    }

    private inline fun <reified T : ViewModel> model(
        owner: ComponentActivity,
        scope: Scope,
        arguments: Bundle? = null,
    ): T = ViewModelProvider.create(owner.viewModelStore,
        KoinViewModelFactory(T::class, scope), MutableCreationExtras(owner.defaultViewModelCreationExtras).apply { if (arguments != null) set(DEFAULT_ARGS_KEY, arguments) })[T::class]
}
