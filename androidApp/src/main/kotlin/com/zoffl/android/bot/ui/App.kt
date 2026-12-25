package com.zoffl.android.bot.ui

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.runtime.serialization.NavBackStackSerializer
import androidx.navigation3.scene.DialogSceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.ui.NavDisplay
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.serialization.SavedStateConfiguration
import androidx.savedstate.serialization.saved
import com.zoffl.android.bot.ui.chat.ChatScreen
import com.zoffl.android.bot.ui.main.MainScreen
import com.zoffl.android.bot.ui.projectdetails.ProjectDetailsDialog
import com.zoffl.android.bot.ui.projects.NewProjectDialog
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.SettingsScreen
import com.zoffl.android.bot.ui.settings.adbsetup.AdbSetupScreen
import com.zoffl.android.bot.ui.theme.systemColorScheme
import kotlin.properties.ReadWriteProperty
import kotlinx.serialization.PolymorphicSerializer
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import org.koin.compose.viewmodel.koinViewModel

private val navigationStateConfiguration = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(Destination.Main::class, Destination.Main.serializer())
            subclass(Destination.NewProject::class, Destination.NewProject.serializer())
            subclass(Destination.ProjectDetails::class, Destination.ProjectDetails.serializer())
            subclass(Destination.Chat::class, Destination.Chat.serializer())
            subclass(Destination.Settings::class, Destination.Settings.serializer())
            subclass(Destination.AdbSetup::class, Destination.AdbSetup.serializer())
        }
    }
}

fun SavedStateRegistryOwner.savedAppBackStack(
    initialDestination: () -> Destination? = { null },
): ReadWriteProperty<Any?, NavBackStack<NavKey>> =
    saved(
        serializer = NavBackStackSerializer(PolymorphicSerializer(NavKey::class)),
        key = "app-back-stack",
        configuration = navigationStateConfiguration,
    ) {
        NavBackStack(*listOfNotNull(Destination.Main(), initialDestination()).toTypedArray())
    }

@Composable
fun rememberAppBackStack(initialDestination: Destination? = null): NavBackStack<NavKey> =
    rememberNavBackStack(
        navigationStateConfiguration,
        *listOfNotNull(Destination.Main(), initialDestination).toTypedArray(),
    )

fun NavBackStack<NavKey>.openChatFromNotification(destination: Destination.Chat) {
    clear()
    add(Destination.Main())
    add(destination)
}

@Composable
fun App(
    initialDestination: Destination? = null,
    backStack: NavBackStack<NavKey> = rememberAppBackStack(initialDestination),
    model: AppViewModel = koinViewModel(),
) {
    val setup by model.state.collectAsState()
    val setupReady = setup is AppUiState.Ready
    val chatStateHolder = rememberSaveableStateHolder()
    val hasBlockedRoute = !setupReady && backStack.any {
        it is Destination.Chat || it is Destination.NewProject || it is Destination.ProjectDetails
    }
    SideEffect {
        if (hasBlockedRoute) {
            backStack.clear()
            backStack.add(Destination.Main())
        }
    }
    fun openChat(destination: Destination.Chat) {
        if (setupReady && destination !in backStack) backStack.add(destination)
    }
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    val back = { dispatcher.onBackPressed() }
    MaterialTheme(colorScheme = systemColorScheme()) {
        val layoutDirection = LocalLayoutDirection.current
        val motion = navigationMotion()
        NavDisplay(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
            backStack = backStack,
            transitionSpec = { motion.transition(layoutDirection) },
            popTransitionSpec = { motion.transition(layoutDirection, pop = true) },
            predictivePopTransitionSpec = { motion.transition(layoutDirection, pop = true) },
            sceneStrategies = listOf(overlaySceneStrategy<NavKey>(), DialogSceneStrategy<NavKey>(), SinglePaneSceneStrategy<NavKey>()),
            entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
            entryProvider = entryProvider {
                entry<Destination.Main> {
                    MainScreen(
                        onOpenChat = { openChat(Destination.Chat()) },
                        onSelectProject = ::openChat,
                        onInspectProject = { destination -> if (setupReady && destination !in backStack) backStack.add(destination) },
                        onNewProject = { if (setupReady && backStack.none { it is Destination.NewProject }) backStack.add(Destination.NewProject()) },
                        onOpenSettings = { backStack.add(Destination.Settings(SettingsDestination.Home())) },
                        onDeviceControlSettings = { backStack.add(Destination.AdbSetup()) },
                        onModelSettings = { backStack.add(Destination.Settings(SettingsDestination.Providers())) },
                        onScreenCredentialSettings = { backStack.add(Destination.Settings(SettingsDestination.ScreenCredential())) },
                        onSearchSettings = { backStack.add(Destination.Settings(SettingsDestination.Search())) },
                    )
                }
                entry<Destination.Chat>(clazzContentKey = { destination ->
                    destination.projectFolder?.let { "chat-$it" } ?: "chat"
                }) { destination ->
                    if (setupReady) {
                        chatStateHolder.SaveableStateProvider(destination.projectFolder?.let { "chat-$it" } ?: "chat") {
                            ChatScreen(destination = destination, onBack = back)
                        }
                    }
                }
                entry<Destination.NewProject>(metadata = DialogSceneStrategy.dialog()) {
                    if (setupReady) {
                        NewProjectDialog(
                            onCreated = { destination ->
                                backStack.removeLastOrNull()
                                openChat(destination)
                            },
                        )
                    }
                }
                entry<Destination.ProjectDetails>(metadata = overlayMetadata()) { destination ->
                    if (setupReady) {
                        ProjectDetailsDialog(
                            destination = destination,
                            onDismiss = { if (backStack.lastOrNull() == destination) backStack.removeLastOrNull() },
                        )
                    }
                }
                entry<Destination.AdbSetup> { AdbSetupScreen(onDone = back) }
                entry<Destination.Settings> { destination ->
                    SettingsScreen(
                        destination = destination,
                        onOpenAdbSetup = { backStack.add(Destination.AdbSetup()) },
                        onExit = { backStack.removeLastOrNull() },
                    )
                }
            },
        )
    }
}
