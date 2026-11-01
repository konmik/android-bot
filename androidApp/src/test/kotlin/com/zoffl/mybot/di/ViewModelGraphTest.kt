package com.zoffl.mybot.di

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.zoffl.mybot.gateway.backup.BackupTransfer
import com.zoffl.mybot.gateway.backup.ProjectBackup
import com.zoffl.mybot.stateful.chat.ChatProjects
import com.zoffl.mybot.stateful.device.DeviceControl
import com.zoffl.mybot.stateful.projects.CreateProject
import com.zoffl.mybot.stateful.projects.ProjectRepository
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.stateful.search.WebSearch
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupConnectionStore
import com.zoffl.mybot.stateful.settings.ProviderSession
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.chat.ChatRouteViewModel
import com.zoffl.mybot.ui.chat.ChatComposerLaunch
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.main.MainViewModel
import com.zoffl.mybot.ui.projects.NewProjectViewModel
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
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
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.Koin
import org.koin.core.module.dsl.singleOf
import org.koin.core.parameter.ParametersDefinition
import org.koin.core.parameter.parametersOf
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
            runCurrent()

            assertSame(main, model<MainViewModel>(owner, scope))
            assertSame(koin.get<DeviceControl>().state, device.state)
            draft.editProjectName("Stored draft")
            draft.editProjectFolder("stored-draft")
            assertSame(draft, model<NewProjectViewModel>(owner, scope))
            assertEquals("Stored draft", model<NewProjectViewModel>(owner, scope).state.value.projectName)
            assertEquals("stored-draft", draft.state.value.projectFolder)

            val connection = BackupConnection("backup.example", "2222", "user", "secret", "/backups")
            koin.get<BackupConnectionStore>().save(connection).assertSuccess()
            home.resume()
            runCurrent()
            assertEquals(connection, home.state.value.connection)
            assertEquals(koin.get<ProviderSession>().state.value, home.state.value.providers)
            assertEquals(koin.get<DeviceControl>().state.value, home.state.value.device)
            assertEquals(owner.packageManager.getPackageInfo(owner.packageName, 0).versionName,
                information.state.value.appVersion)
            assertSame(koin.get<ProjectBackup>(), koin.get<BackupTransfer>())
            assertSame(koin.get<ProjectSessionRegistry>(), koin.get<ChatProjects>())
        }
    }

    @Test
    fun navigationParametersReachTheirOwnScreensAndProjectCreationUsesTheRepository() = runTest {
        graph { koin, owner, scope ->
            val id = koin.get<CreateProject>().invoke("Graph project", "graph-project").assertSuccess()
            runCurrent()
            val project = koin.get<ProjectRepository>().project(id).assertSuccess()
            assertEquals("Graph project", project.name)
            assertEquals("graph-project", project.folder)
            assertEquals(null, koin.get<ProjectRepository>().state.value.selectedId)

            val selection = model<ProviderSelectionViewModel>(owner, scope) {
                parametersOf(ProviderRoute.Selection("oauth"))
            }
            assertEquals("oauth", selection.state.value.method)
            assertEquals("oauth", selection.query().method)
            val engine = model<SearchEngineViewModel>(owner, scope) {
                parametersOf(SettingsDestination.SearchEditor("engine-id", true), koin.get<WebSearch>())
            }
            assertEquals("engine-id", engine.state.value.engineId)
            assertEquals(true, engine.state.value.adding)

            koin.get<ProjectSessionRegistry>().select(id).assertSuccess()
            val sessionId = requireNotNull(koin.get<ProjectSessionRegistry>().state.value.chat.sessionId)
            val route = model<ChatRouteViewModel>(owner, scope) { parametersOf(Destination.Chat(id)) }
            val composer = model<ChatViewModel>(owner, scope) {
                parametersOf(ChatComposerLaunch(sessionId, id, route.state.value.routeId))
            }
            assertEquals(sessionId, composer.state.value.assertSuccess().sessionId)
            assertEquals("Graph project", composer.state.value.assertSuccess().projectName)
            composer.editPrompt(TextFieldValue("Unsent draft"))
            runCurrent()
            assertEquals("Unsent draft", composer.state.value.assertSuccess().composer.prompt.text)
        }
    }

    private suspend fun TestScope.graph(action: suspend (Koin, ComponentActivity, Scope) -> Unit) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        fun testDispatcher(): CoroutineDispatcher = dispatcher
        Dispatchers.setMain(dispatcher)
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.cacheDir.absolutePath
        val container = koinApplication {
            androidContext(app)
            modules(sharedModule(), deviceModule(), viewModelModule(), module { singleOf(::testDispatcher) })
        }
        val scope = container.koin.createScope("graph", named("graph"))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val owner = controller.get()
        try {
            action(container.koin, owner, scope)
        } finally {
            owner.viewModelStore.clear()
            container.koin.get<ProjectSessionRegistry>().close()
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
        noinline parameters: ParametersDefinition? = null,
    ): T = ViewModelProvider.create(owner.viewModelStore,
        KoinViewModelFactory(T::class, scope, params = parameters), owner.defaultViewModelCreationExtras)[T::class]
}
