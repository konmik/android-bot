package com.zoffl.mybot.app.ui

import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.zoffl.mybot.app.ui.chat.ChatDestination
import com.zoffl.mybot.app.ui.chat.ChatScreen
import com.zoffl.mybot.app.ui.projects.ProjectsDestination
import com.zoffl.mybot.app.ui.projects.ProjectsScreen

@Composable
fun AppNavigation() {
    val backStack = rememberNavBackStack(ProjectsDestination)
    NavDisplay(
        backStack = backStack,
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        entryProvider = entryProvider {
            entry<ProjectsDestination> {
                ProjectsScreen(onOpenChat = { destination ->
                    if (backStack.lastOrNull() == ProjectsDestination) backStack.add(destination)
                })
            }
            entry<ChatDestination> { destination ->
                ChatScreen(destination = destination, onBack = {
                    if (backStack.lastOrNull() == destination) backStack.removeLastOrNull()
                })
            }
        },
    )
}
