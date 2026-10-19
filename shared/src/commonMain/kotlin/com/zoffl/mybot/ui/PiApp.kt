package com.zoffl.mybot.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.chat.PiChatScreen
import com.zoffl.mybot.ui.drawer.DrawerMenu
import kotlinx.coroutines.launch
import com.zoffl.mybot.ui.settings.SettingsScreen

enum class AppScreen { Chat, Settings }

@Composable
fun PiApp(
    state: ChatState,
    onSend: (String) -> Unit,
    loadKey: suspend () -> String,
    saveKey: suspend (String) -> Unit,
    backHandler: @Composable (Boolean, () -> Unit) -> Unit = { _, _ -> },
) {
    var screen by rememberSaveable { mutableStateOf(AppScreen.Chat) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val savedState = rememberSaveableStateHolder()
    var notice by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val back = {
        if (drawer.isOpen) scope.launch { drawer.close() }
        else if (!saving) screen = AppScreen.Chat
        Unit
    }
    backHandler(drawer.isOpen || screen == AppScreen.Settings, back)
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        ModalNavigationDrawer(
            drawerState = drawer,
            gesturesEnabled = screen == AppScreen.Chat,
            drawerContent = {
                DrawerMenu(
                    settingsSelected = screen == AppScreen.Settings,
                    onSettings = {
                        scope.launch {
                            drawer.close()
                            notice = null
                            screen = AppScreen.Settings
                        }
                    },
                )
            },
        ) {
            when (screen) {
                AppScreen.Chat -> savedState.SaveableStateProvider(AppScreen.Chat) {
                    PiChatScreen(state, onSend, onOpenMenu = { scope.launch { drawer.open() } }, notice = notice)
                }
                AppScreen.Settings -> SettingsScreen(
                    loadKey = loadKey,
                    saveKey = saveKey,
                    onSaving = { saving = it },
                    onCancel = { screen = AppScreen.Chat },
                    onSaved = {
                        notice = "API key saved."
                        screen = AppScreen.Chat
                    },
                )
            }
        }
    }
}

