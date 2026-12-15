package com.zoffl.mybot.ui

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.DialogSceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.ui.NavDisplay
import androidx.savedstate.serialization.SavedStateConfiguration
import com.zoffl.mybot.ui.chat.ChatScreen
import com.zoffl.mybot.ui.main.MainScreen
import com.zoffl.mybot.ui.projects.NewProjectDialog
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.SettingsScreen
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupScreen
import com.zoffl.mybot.ui.theme.systemColorScheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import org.koin.compose.viewmodel.koinViewModel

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
    initialDestination: Destination? = null,
    navigationRequests: Flow<Destination.Chat> = emptyFlow(),
    model: AppViewModel = koinViewModel(),
) {
    val setup by model.state.collectAsState()
    val setupReady = setup is AppUiState.Ready
    val context = LocalContext.current
    val backStack = rememberNavBackStack(
        navigationStateConfiguration,
        *listOfNotNull(Destination.Main(), initialDestination).toTypedArray(),
    )
    val chatStateHolder = rememberSaveableStateHolder()
    val lifecycleOwner = LocalLifecycleOwner.current
    SideEffect {
        if (!setupReady && backStack.any { it is Destination.Chat }) {
            backStack.clear()
            backStack.add(Destination.Main())
        }
    }
    fun openChat(destination: Destination.Chat) {
        if (setupReady && destination !in backStack) backStack.add(destination)
    }
    LaunchedEffect(navigationRequests, lifecycleOwner, setupReady) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            navigationRequests.collect { destination ->
                backStack.clear()
                backStack.add(Destination.Main())
                openChat(destination)
            }
        }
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
            sceneStrategies = listOf(DialogSceneStrategy<NavKey>(), SinglePaneSceneStrategy<NavKey>()),
            entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
            entryProvider = entryProvider {
                entry<Destination.Main> {
                    MainScreen(
                        onOpenChat = { openChat(Destination.Chat()) },
                        onSelectProject = ::openChat,
                        onNewProject = { backStack.add(Destination.NewProject()) },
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
                    NewProjectDialog(
                        onCreated = { destination ->
                            backStack.removeLastOrNull()
                            openChat(destination)
                        },
                        onUnavailable = { backStack.removeLastOrNull() },
                    )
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
