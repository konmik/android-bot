package com.zoffl.mybot

import android.Manifest
import android.content.ComponentName
import android.app.NotificationManager
import android.os.Build
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.adb.AdbPairingService
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupActions
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.compose.runtime.remember
import androidx.lifecycle.SavedStateHandle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.compose.ui.tooling.preview.Preview
import com.zoffl.mybot.ui.chat.ChatContent
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.settings.BackupSettings
import com.zoffl.mybot.backup.SessionBackup
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.monitor.DiskMonitor
import com.zoffl.mybot.notifications.UserNotifications
import com.zoffl.mybot.ui.ChatNavigationRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.android.get
import androidx.compose.ui.platform.LocalContext
import org.koin.android.ext.koin.androidContext
import org.koin.compose.KoinApplicationPreview
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.sharedModule

class MainActivity : ComponentActivity() {
    companion object {
        const val OPEN_ADB_SETUP = "com.zoffl.mybot.OPEN_ADB_SETUP"
    }

    private val adbSetupModel by viewModels<AdbSetupViewModel> {
        viewModelFactory {
            initializer { AdbSetupViewModel(createSavedStateHandle(), get(), HiddenApps.enabled, AdbPairingService.status) }
        }
    }
    private var navigationRequest by mutableStateOf<Destination?>(null)
    private val adbPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        adbSetupModel.permissionsReturned(results.values.all { it })
    }

    private val binding = MutableStateFlow<SessionService.SessionBinder?>(null)
    private var bound = false
    private var chatRequest by mutableStateOf<ChatNavigationRequest?>(null)
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binding.value = service as SessionService.SessionBinder
        }

        override fun onServiceDisconnected(name: ComponentName) {
            binding.value = null
            reloadProvidersAfterBinding()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        navigationRequest = if ((savedInstanceState == null && intent.action == OPEN_ADB_SETUP) ||
            savedInstanceState?.getBoolean("open-adb-setup") == true) Destination.AdbSetup() else null
        adbSetupModel.bind(AdbSetupActions(
            missingPermissions = {
                adbSetupModel.requiredPermissions(
                    notificationsGranted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
                    localNetworkGranted = Build.VERSION.SDK_INT < 37 || checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED,
                )
            },
            requestPermissions = { adbPermissions.launch(it.toTypedArray()) },
            notificationsEnabled = { getSystemService(NotificationManager::class.java).areNotificationsEnabled() },
            startPairing = { startForegroundService(Intent(this, AdbPairingService::class.java).setAction(AdbPairingService.START)) },
        ))
        chatRequest = if (savedInstanceState == null) UserNotifications.chatRequest(intent) else {
            savedInstanceState.getString("notification-project")?.let { projectId ->
                savedInstanceState.getString("notification-request")?.let { ChatNavigationRequest(it, projectId) }
            }
        }

        val preferences = getPreferences(MODE_PRIVATE)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !preferences.getBoolean("notification-permission-requested", false)) {
            preferences.edit { putBoolean("notification-permission-requested", true) }
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val backupSettings = get<BackupSettings>()
        val screenCredentials = get<com.zoffl.mybot.settings.ScreenCredentials>()
        val monitor = get<ProcessMonitor>()
        val diskMonitor = get<DiskMonitor>()
        val sessionBackup = get<SessionBackup>()
        val appVersion = packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName
        val appState = get<AppStateService>()
        appState.update { it.copy(appName = getString(R.string.app_name), appVersion = appVersion) }
        setContent {
            val currentBinding by binding.collectAsState()
            val currentSession = currentBinding?.session
            val providers = currentBinding?.providers
            App(
                appStateService = appState,
                saveScreenCredential = screenCredentials::save,
                removeScreenCredential = screenCredentials::remove,
                adbSetupModel = adbSetupModel,
                navigationRequest = navigationRequest,
                onNavigationRequestHandled = { navigationRequest = null },
                onSend = { currentSession?.send(it) },
                onSendImages = { prompt, images -> currentSession?.send(prompt, images) ?: false },
                onLoadOlder = { currentSession?.loadOlder() },
                loadProviders = { awaitBinder().providers.load() },
                queryProviders = { awaitBinder().providers.query(it) },
                refreshProviders = { awaitBinder().providers.refresh() },
                cancelProviderRefresh = { providers?.cancelRefresh() },
                releaseProviders = { providers?.releaseScreen() },
                loginProvider = { provider, method -> awaitBinder().providers.login(provider, method) },
                setDefaultModel = { awaitBinder().providers.setDefault(it) },
                respondToAuth = { request, value -> providers?.respond(request, value) },
                cancelAuth = { providers?.cancelAuth() },
                loadMonitor = monitor::load,
                loadDiskUsage = diskMonitor::load,
                loadBackup = backupSettings::load,
                saveBackup = backupSettings::save,
                onBackup = {
                    val sessions = awaitBinder().session
                    sessions.backup { projects ->
                        sessionBackup.upload(backupSettings.load(), projects, sessions.chatSessionId)
                    }
                },
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) },
                onSelectProject = { awaitBinder().session.select(it) },
                onCreateProject = { name, folder -> awaitBinder().session.create(name, folder) },
                onClearProject = { awaitBinder().session.clear() },
                chatRequest = chatRequest.takeIf { currentSession != null },
                onChatRequestHandled = { id -> if (chatRequest?.id == id) chatRequest = null },
            )
        }
    }

    private suspend fun awaitBinder(): SessionService.SessionBinder = binding.filterNotNull().first { it.available }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == OPEN_ADB_SETUP) navigationRequest = Destination.AdbSetup()
        else chatRequest = UserNotifications.chatRequest(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("open-adb-setup", navigationRequest == Destination.AdbSetup())
        chatRequest?.let {
            outState.putString("notification-project", it.projectId)
            outState.putString("notification-request", it.id)
        }
        super.onSaveInstanceState(outState)
    }

    private fun reloadProvidersAfterBinding() {
        lifecycleScope.launch {
            try {
                awaitBinder().providers.load()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (binding.value?.available == false) {
            binding.value = null
            reloadProvidersAfterBinding()
        }
        get<com.zoffl.mybot.schedule.ScheduleTasks>().restore()
        val intent = Intent(this, SessionService::class.java)
        startService(intent)
        bound = bindService(intent, connection, BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onStop()
    }
}

@Preview
@Composable
fun AppAndroidPreview() {
    val context = LocalContext.current
    val composer = remember { ChatViewModel(SavedStateHandle(), null, AppStateService()) }
    KoinApplicationPreview(application = {
        androidContext(context)
        modules(sharedModule(koin), deviceModule())
    }) {
        ChatContent(composerModel = composer)
    }
}
