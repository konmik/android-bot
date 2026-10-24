package com.zoffl.mybot.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import com.zoffl.mybot.backup.BackupBusyException
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.ui.settings.providers.ProvidersScreen
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionScreen
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlScreen
import com.zoffl.mybot.ui.settings.home.SettingsHomeScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class SettingsPhase { Loading, Editing, SavingProvider, SavingBackup, BackingUp }

@Composable
internal fun SettingsScreen(
    page: SettingsPage,
    onPageChange: (SettingsPage) -> Unit,
    loadProviders: suspend () -> ProviderCatalog,
    loginProvider: suspend (String, String) -> ProviderCatalog,
    setDefaultModel: suspend (ModelRef) -> ProviderCatalog,
    providerAuth: ProviderAuthState,
    respondToAuth: (String, String) -> Unit,
    cancelAuth: () -> Unit,
    onSaving: (Boolean) -> Unit,
    onBack: () -> Unit,
    loadBackup: suspend () -> BackupConnection = { BackupConnection() },
    saveBackup: suspend (BackupConnection) -> Unit = {},
    actionsRunning: Boolean = false,
    onBackup: suspend () -> String = { error("Backup is unavailable.") },
    deviceControlConnected: Boolean = false,
    onDeviceControlSettings: () -> Unit = {},
) {
    var catalog by remember { mutableStateOf(ProviderCatalog()) }
    var phase by remember { mutableStateOf(SettingsPhase.Loading) }
    var providerError by remember { mutableStateOf<String?>(null) }
    var savedBackup by remember { mutableStateOf(BackupConnection()) }
    var backup by remember { mutableStateOf(BackupConnection()) }
    var backupError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var previousPage by remember { mutableStateOf(page) }
    val enabled = phase == SettingsPhase.Editing
    LaunchedEffect(Unit) {
        onSaving(true)
        try {
            catalog = loadProviders()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            providerError = "Could not load providers."
        }
        try {
            savedBackup = loadBackup()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            backupError = "Could not load the backup settings."
        }
        backup = savedBackup
        phase = SettingsPhase.Editing
        onSaving(false)
    }
    LaunchedEffect(page) {
        if (previousPage == SettingsPage.BackupConnection && page != previousPage) backupError = null
        previousPage = page
        if (page == SettingsPage.BackupConnection) backup = savedBackup
    }
    fun navigate(destination: SettingsPage) {
        if (phase != SettingsPhase.Editing) return
        notice = null
        onPageChange(destination)
    }
    fun updateProviders(action: suspend () -> ProviderCatalog) {
        if (phase != SettingsPhase.Editing) return
        phase = SettingsPhase.SavingProvider
        providerError = null
        onSaving(true)
        scope.launch {
            try {
                catalog = action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                providerError = "Could not update provider settings."
            } finally {
                phase = SettingsPhase.Editing
                onSaving(false)
            }
        }
    }
    fun saveConnection() {
        if (phase != SettingsPhase.Editing) return
        val connection = backup.normalized()
        backupError = connection.validationError()
        if (backupError != null) return
        phase = SettingsPhase.SavingBackup
        onSaving(true)
        scope.launch {
            try {
                saveBackup(connection)
                savedBackup = connection
                backupError = null
                notice = "Backup settings saved."
                onPageChange(SettingsPage.Home)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                backupError = "Could not save the backup settings. Try again."
            } finally {
                phase = SettingsPhase.Editing
                onSaving(false)
            }
        }
    }
    fun runBackup() {
        if (phase != SettingsPhase.Editing) return
        notice = null
        if (actionsRunning) {
            backupError = BackupBusyException().message
            return
        }
        phase = SettingsPhase.BackingUp
        backupError = null
        onSaving(true)
        scope.launch {
            try {
                notice = "Backup saved as ${onBackup()}."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (busy: BackupBusyException) {
                backupError = busy.message
            } catch (_: Exception) {
                backupError = "Could not complete the backup. Check the saved connection and try again."
            } finally {
                phase = SettingsPhase.Editing
                onSaving(false)
            }
        }
    }
    NavDisplay(
        backStack = listOfNotNull(page.parent, page),
        onBack = onBack,
        entryProvider = entryProvider {
            entry<SettingsPage> { displayedPage ->
                val scrollState = rememberScrollState()
                Scaffold(modifier = Modifier.imePadding(), containerColor = MaterialTheme.colorScheme.surface) { insets ->
                    Column(Modifier.fillMaxSize().padding(insets)) {
                        Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { if (phase == SettingsPhase.Editing) onBack() }, enabled = enabled) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                            }
                            Text(displayedPage.title, style = MaterialTheme.typography.headlineSmall)
                        }
                        Column(Modifier.weight(1f).verticalScroll(scrollState).padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            if (displayedPage == page) notice?.let { Text(it) }
                            when (displayedPage) {
                                SettingsPage.Home -> SettingsHomeScreen(
                                    catalog.defaultModel?.let { ref ->
                                        "${catalog.models.firstOrNull { it.ref == ref }?.name ?: ref.modelId} / ${catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider}"
                                    } ?: if (catalog.providers.any { it.authenticated }) "Choose a default model" else "No authenticated providers",
                                    deviceControlConnected,
                                    savedBackup.host, enabled, ::navigate, ::runBackup)
                                SettingsPage.Providers -> ProvidersScreen(catalog,
                                    phase == SettingsPhase.Loading || phase == SettingsPhase.SavingProvider,
                                    providerError, { updateProviders(loadProviders) },
                                    { provider, method -> updateProviders { loginProvider(provider, method) } },
                                    { ref -> updateProviders { setDefaultModel(ref) } },
                                    providerAuth, respondToAuth, cancelAuth, enabled)
                                SettingsPage.DeviceControl -> DeviceControlScreen(deviceControlConnected, enabled) {
                                    if (phase == SettingsPhase.Editing) onDeviceControlSettings()
                                }
                                SettingsPage.BackupConnection -> BackupConnectionScreen(backup, backupError, enabled,
                                    { if (phase == SettingsPhase.Editing) { backup = it; backupError = null } }, ::saveConnection, onBack)
                            }
                            if (displayedPage == SettingsPage.Home) {
                                providerError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                                backupError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                            }
                            when (phase) {
                                SettingsPhase.Loading -> Text("Loading settings...")
                                SettingsPhase.SavingProvider -> Unit
                                SettingsPhase.SavingBackup -> Text("Saving backup settings...")
                                SettingsPhase.BackingUp -> Text("Backing up...")
                                SettingsPhase.Editing -> Unit
                            }
                        }
                    }
                }
            }
        },
    )
}
