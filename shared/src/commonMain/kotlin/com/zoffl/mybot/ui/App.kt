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
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.ui.projects.NewProjectDialog
import kotlinx.coroutines.CancellationException
import com.zoffl.mybot.ui.chat.ChatScreen
import com.zoffl.mybot.ui.drawer.DrawerMenu
import com.zoffl.mybot.ui.main.MainScreen
import kotlinx.coroutines.launch
import com.zoffl.mybot.ui.settings.SettingsScreen
import com.zoffl.mybot.settings.BackupConnection

enum class AppScreen { Main, Chat, Settings }

@Composable
fun App(
    state: ChatState,
    onSend: (String) -> Unit,
    loadKey: suspend () -> String,
    saveKey: suspend (String) -> Unit,
    backHandler: @Composable (Boolean, () -> Unit) -> Unit = { _, _ -> },
    projects: ProjectsState = ProjectsState(),
    onSelectProject: suspend (String?) -> Unit = {},
    onCreateProject: suspend (String, String) -> Unit = { _, _ -> },
    onClearProject: suspend () -> Unit = {},
    loadBackup: suspend () -> BackupConnection = { BackupConnection() },
    saveBackup: suspend (BackupConnection) -> Unit = {},
    onBackup: suspend () -> String = { error("Backup is unavailable.") },
    appName: String = "Assistant",
) {
    var screen by rememberSaveable { mutableStateOf(AppScreen.Main) }
    var settingsOrigin by rememberSaveable { mutableStateOf(AppScreen.Main) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val savedState = rememberSaveableStateHolder()
    var notice by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var newProject by rememberSaveable { mutableStateOf(false) }
    var projectError by remember { mutableStateOf<String?>(null) }
    var changingProject by remember { mutableStateOf(false) }
    fun changeProject(action: suspend () -> Unit) {
        if (changingProject) return
        changingProject = true
        scope.launch {
            try {
                action()
                newProject = false
                projectError = null
                notice = null
                screen = AppScreen.Chat
                drawer.close()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (newProject) projectError = error.message ?: "Could not create the project."
                else notice = error.message ?: "Could not open the project."
            } finally {
                changingProject = false
            }
        }
    }
    val back = {
        if (drawer.isOpen) scope.launch { drawer.close() }
        else if (!saving) screen = if (screen == AppScreen.Settings) settingsOrigin else AppScreen.Main
        Unit
    }
    backHandler(drawer.isOpen || screen != AppScreen.Main, back)
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        ModalNavigationDrawer(
            drawerState = drawer,
            gesturesEnabled = screen != AppScreen.Settings,
            drawerContent = {
                DrawerMenu(
                    appName = appName,
                    projects = projects,
                    onSelectProject = { id -> changeProject { onSelectProject(id) } },
                    enabled = !changingProject,
                    chatSelected = screen == AppScreen.Chat,
                    settingsSelected = screen == AppScreen.Settings,
                    onSettings = {
                        notice = null
                        if (screen != AppScreen.Settings) settingsOrigin = screen
                        screen = AppScreen.Settings
                        scope.launch {
                            drawer.close()
                        }
                    },
                )
            },
        ) {
            when (screen) {
                AppScreen.Main -> MainScreen(
                    projects = projects,
                    onOpenChat = { changeProject { onSelectProject(null) } },
                    onSelectProject = { id -> changeProject { onSelectProject(id) } },
                    onNewProject = { projectError = null; newProject = true },
                    onOpenMenu = { scope.launch { drawer.open() } },
                    enabled = !changingProject,
                    notice = notice,
                    appName = appName,
                )
                AppScreen.Chat -> savedState.SaveableStateProvider(projects.selectedId ?: AppScreen.Chat) {
                    ChatScreen(state, onSend, onOpenMenu = { scope.launch { drawer.open() } }, notice = notice,
                        projectName = projects.selected?.name, sessionId = projects.selected?.sessionId,
                        onClear = { changeProject { onClearProject() } }, changingProject = changingProject, appName = appName)
                }
                AppScreen.Settings -> SettingsScreen(
                    loadKey = loadKey,
                    saveKey = saveKey,
                    onSaving = { saving = it },
                    onCancel = { screen = settingsOrigin },
                    onSaved = {
                        notice = "API key saved."
                        screen = settingsOrigin
                    },
                    onBackup = onBackup,
                    actionsRunning = state.phase == ChatPhase.Starting || state.phase == ChatPhase.Responding,
                    loadBackup = loadBackup,
                    saveBackup = saveBackup,
                    onBackupSaved = {
                        notice = "Backup settings saved."
                        screen = settingsOrigin
                    },
                )
            }
        }
        if (newProject) NewProjectDialog(
            saving = changingProject,
            error = projectError,
            onDismiss = { newProject = false },
            onCreate = { name, folder -> changeProject { onCreateProject(name, folder) } },
        )
    }
}

