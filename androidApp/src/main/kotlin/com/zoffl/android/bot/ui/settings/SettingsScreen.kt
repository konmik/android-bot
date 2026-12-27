package com.zoffl.android.bot.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.DialogSceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.ui.NavDisplay
import com.zoffl.android.bot.ui.navigationMotion
import com.zoffl.android.bot.ui.transition
import com.zoffl.android.bot.ui.settings.appinformation.AppInformationScreen
import com.zoffl.android.bot.ui.settings.backupconnection.BackupConnectionScreen
import com.zoffl.android.bot.ui.settings.datapolicy.DataPolicyScreen
import com.zoffl.android.bot.ui.settings.defaultmodel.DefaultModelScreen
import com.zoffl.android.bot.ui.settings.devicecontrol.DeviceControlScreen
import com.zoffl.android.bot.ui.settings.home.SettingsHomeScreen
import com.zoffl.android.bot.ui.settings.licenses.LicensesScreen
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthScreen
import com.zoffl.android.bot.ui.settings.providers.ProviderMethodsDialog
import com.zoffl.android.bot.ui.settings.providers.ProviderSetupDialog
import com.zoffl.android.bot.ui.settings.providers.ProvidersScreen
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorScreen
import com.zoffl.android.bot.ui.settings.providerselection.ProviderSelectionScreen
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.settings.schedule.ScheduleHistoryScreen
import com.zoffl.android.bot.ui.settings.schedule.ScheduleScreen
import com.zoffl.android.bot.ui.settings.search.SearchScreen
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueScreen
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineScreen
import com.zoffl.android.bot.ui.settings.screencredential.ScreenCredentialScreen

@Composable
fun SettingsScreen(
    destination: Destination.Settings,
    onExit: () -> Unit,
    onOpenAdbSetup: () -> Unit,
) {
    val backStack = rememberNavBackStack(destination.page)
    fun navigate(route: SettingsRoute) { backStack.add(route) }
    val pop = {
        if (backStack.size > 1) backStack.removeLastOrNull() else onExit()
        Unit
    }
    fun popProviderRoutes() {
        while (backStack.lastOrNull() is ProviderRoute) backStack.removeLastOrNull()
    }
    fun finishCurrentProviderAuth(route: ProviderRoute.Authentication) {
        if (route.draftId != null) pop() else popProviderRoutes()
    }
    fun finishProviderAuth(route: ProviderRoute.Authentication) {
        if (backStack.lastOrNull() == route) finishCurrentProviderAuth(route)
    }
    val layoutDirection = LocalLayoutDirection.current
    val motion = navigationMotion()
    NavDisplay(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        transitionSpec = { motion.transition(layoutDirection) },
        popTransitionSpec = { motion.transition(layoutDirection, pop = true) },
        predictivePopTransitionSpec = { motion.transition(layoutDirection, pop = true) },
        backStack = backStack,
        sceneStrategies = listOf(DialogSceneStrategy<NavKey>(), SinglePaneSceneStrategy<NavKey>()),
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
        entryProvider = entryProvider {
            entry<SettingsDestination.Home> { SettingsHomeScreen(::navigate) }
            entry<SettingsDestination.Providers> { route ->
                ProvidersScreen(
                    onDefaultModel = { if (backStack.lastOrNull() == route) navigate(SettingsDestination.DefaultModel()) },
                    onNavigate = { next -> if (backStack.lastOrNull() == route) navigate(next) },
                )
            }
            entry<SettingsDestination.DefaultModel> {
                DefaultModelScreen()
            }
            entry<SettingsDestination.DeviceControl> { DeviceControlScreen(onOpenAdbSetup) }
            entry<SettingsDestination.Search> { route ->
                SearchScreen(
                    onAdd = { if (backStack.lastOrNull() == route) navigate(SettingsDestination.SearchCatalogue()) },
                    onEdit = { editor -> if (backStack.lastOrNull() == route) navigate(editor) },
                )
            }
            entry<SettingsDestination.SearchCatalogue> { route ->
                SearchCatalogueScreen(
                    onSelect = { editor -> if (backStack.lastOrNull() == route) navigate(editor) },
                )
            }
            entry<SettingsDestination.SearchEditor>(clazzContentKey = { "search-engine:${it.engineId}:${it.adding}" }) { route ->
                SearchEngineScreen(
                    destination = route,
                    onBack = { if (backStack.lastOrNull() == route) pop() },
                    onSaved = {
                        if (backStack.lastOrNull() != route) return@SearchEngineScreen
                        val index = backStack.indexOfLast { it is SettingsDestination.Search }
                        if (index < 0) pop() else while (backStack.lastIndex > index) backStack.removeLastOrNull()
                    },
                )
            }
            entry<SettingsDestination.ScreenCredential> { ScreenCredentialScreen() }
            entry<SettingsDestination.Schedule> { route ->
                ScheduleScreen(
                    onOpenHistory = { if (backStack.lastOrNull() == route) navigate(SettingsDestination.ScheduleHistory()) },
                )
            }
            entry<SettingsDestination.ScheduleHistory> { ScheduleHistoryScreen() }
            entry<SettingsDestination.BackupConnection> { route ->
                BackupConnectionScreen(onBack = { if (backStack.lastOrNull() == route) pop() })
            }
            entry<SettingsDestination.AppInformation> { AppInformationScreen() }
            entry<SettingsDestination.DataPolicy> { DataPolicyScreen() }
            entry<SettingsDestination.Licenses> { LicensesScreen() }
            entry<ProviderRoute.ProviderMethods>(
                clazzContentKey = { "provider-methods:${it.provider}" },
                metadata = DialogSceneStrategy.dialog(),
            ) { route ->
                ProviderMethodsDialog(
                    destination = route,
                    onNavigate = { next -> if (backStack.lastOrNull() == route) navigate(next) },
                    onDismiss = { if (backStack.lastOrNull() == route) pop() },
                )
            }
            entry<ProviderRoute.Setup>(
                clazzContentKey = { "provider-setup:${it.provider}:${it.method}" },
                metadata = DialogSceneStrategy.dialog(),
            ) { route ->
                ProviderSetupDialog(
                    destination = route,
                    onDismiss = { if (backStack.lastOrNull() == route) pop() },
                )
            }
            entry<ProviderRoute.Selection> { route ->
                ProviderSelectionScreen(
                    onNavigate = { next -> if (backStack.lastOrNull() == route) navigate(next) },
                    onBack = { if (backStack.lastOrNull() == route) pop() },
                )
            }
            entry<ProviderRoute.Editor>(clazzContentKey = { "provider-editor:${it.provider}" }) { route ->
                ProviderEditorScreen(
                    destination = route,
                    onBack = { if (backStack.lastOrNull() == route) pop() },
                    onAuthenticate = { authentication -> if (backStack.lastOrNull() == route) navigate(authentication) },
                    onSaved = {
                        if (backStack.lastOrNull() == route) popProviderRoutes()
                    },
                )
            }
            entry<ProviderRoute.Authentication>(
                clazzContentKey = { "provider-auth:${it.provider}:${it.method}:${it.draftId.orEmpty()}" },
            ) { route ->
                ProviderAuthScreen(
                    destination = route,
                    onBack = { if (backStack.lastOrNull() == route) pop() },
                    onComplete = { finishProviderAuth(route) },
                )
            }
        },
    )
}
