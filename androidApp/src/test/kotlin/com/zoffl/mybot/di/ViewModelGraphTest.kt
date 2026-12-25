package com.zoffl.mybot.di

import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.viewmodel.MutableCreationExtras
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.ExternalStorageAccessRule
import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.stateful.backup.ProjectBackup
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.service.device.DeviceSocketServer
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.ui.chat.ChatUiState
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.main.MainViewModel
import com.zoffl.mybot.ui.projects.NewProjectUiState
import com.zoffl.mybot.ui.projects.NewProjectViewModel
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.mybot.ui.settings.home.BackupSectionState
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionUiState
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthStage
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineUiState
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.resolve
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
    @get:Rule val storage = ExternalStorageAccessRule()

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
            assertEquals(null, home.state.value.defaultModelSummary)
            assertEquals(false, home.state.value.deviceConnected)
            assertEquals(owner.packageManager.getPackageInfo(owner.packageName, 0).versionName,
                information.state.value.version?.resolve(owner))
            assertSame(koin.get<ProjectBackup>(), koin.get<ProjectBackup>())
            assertSame(koin.get<ProjectChats>(), koin.get<ProjectChats>())
            assertSame(koin.get<DeviceSocketServer>(), koin.get<DeviceSocketServer>())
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
            assertTrue(selection.state.value is ProviderSelectionUiState.Loading)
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
