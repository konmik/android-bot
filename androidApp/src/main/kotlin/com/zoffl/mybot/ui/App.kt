package com.zoffl.mybot.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.core.splashscreen.SplashScreen
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.scene.DialogSceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import androidx.savedstate.serialization.SavedStateConfiguration
import com.zoffl.mybot.ui.projects.NewProjectDialog
import com.zoffl.mybot.ui.main.MainScreen
import com.zoffl.mybot.ui.settings.SettingsScreen
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupScreen
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.theme.systemColorScheme
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import com.zoffl.mybot.ui.chat.ChatScreen

private val navigationStateConfiguration = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(Destination.Main::class, Destination.Main.serializer())
            subclass(Destination.NewProject::class, Destination.NewProject.serializer())
            subclass(Destination.Chat::class, Destination.Chat.serializer())
            subclass(Destination.Settings::class, Destination.Settings.serializer())
            subclass(Destination.AdbSetup::class, Destination.AdbSetup.serializer())
        }
    }
}

@Composable
fun App(
    navigationRequest: Destination? = null,
    onNavigationRequestHandled: () -> Unit = {},
    chatRequest: ChatNavigationRequest? = null,
    onChatRequestHandled: (String) -> Unit = {},
    adbSetupModel: AdbSetupViewModel,
    splashScreen: SplashScreen? = null,
) {
    val backStack = rememberNavBackStack(navigationStateConfiguration, Destination.Main())
    LaunchedEffect(navigationRequest) {
        navigationRequest?.let { destination ->
            if (backStack.last() != destination) backStack.add(destination)
            onNavigationRequestHandled()
        }
    }
    LaunchedEffect(chatRequest) {
        chatRequest?.let { request ->
            backStack.clear()
            backStack.add(Destination.Main())
            backStack.add(Destination.Chat(request.projectId))
            onChatRequestHandled(request.id)
        }
    }
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    val back = { dispatcher.onBackPressed() }
    MaterialTheme(colorScheme = systemColorScheme()) {
        val layoutDirection = LocalLayoutDirection.current
        val motion = navigationMotion()
        NavDisplay(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
            backStack = backStack,
            transitionSpec = { motion.transition(layoutDirection) },
            popTransitionSpec = { motion.transition(layoutDirection, pop = true) },
            predictivePopTransitionSpec = { motion.transition(layoutDirection, pop = true) },
            sceneStrategies = listOf(DialogSceneStrategy<NavKey>(), SinglePaneSceneStrategy<NavKey>()),
            entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
            entryProvider = entryProvider {
            entry<Destination.Main> {
                MainScreen(
                    splashScreen = splashScreen,
                    onOpenChat = { backStack.add(Destination.Chat()) },
                    onSelectProject = { backStack.add(it) },
                    onNewProject = { backStack.add(Destination.NewProject()) },
                    onOpenSettings = { backStack.add(Destination.Settings(SettingsDestination.Home())) },
                    onDeviceControlSettings = { backStack.add(Destination.AdbSetup()) },
                    onModelSettings = {
                        backStack.add(Destination.Settings(SettingsDestination.Providers()))
                    },
                    onScreenCredentialSettings = {
                        backStack.add(Destination.Settings(SettingsDestination.ScreenCredential()))
                    },
                    onSearchSettings = {
                        backStack.add(Destination.Settings(SettingsDestination.Search()))
                    },
                )
            }
            entry<Destination.Chat> { destination ->
                ChatScreen(destination = destination, onBack = back)
            }
            entry<Destination.NewProject>(metadata = DialogSceneStrategy.dialog()) {
                NewProjectDialog(onCreated = { destination ->
                    backStack.removeLastOrNull()
                    backStack.add(destination)
                }, onUnavailable = { backStack.removeLastOrNull() })
            }
            entry<Destination.AdbSetup> {
                AdbSetupScreen(onDone = back, model = adbSetupModel)
            }
            entry<Destination.Settings> { destination ->
                SettingsScreen(
                    destination = destination,
                    onOpenAdbSetup = { backStack.add(Destination.AdbSetup()) },
                    onExit = { backStack.removeLastOrNull() },
                )
            }
        })
    }
}

