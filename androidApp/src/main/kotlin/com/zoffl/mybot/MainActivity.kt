package com.zoffl.mybot

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.tooling.preview.Preview
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.chat.ChatScreen
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.settings.ProviderModelsClient
import com.zoffl.mybot.settings.BackupSettings
import com.zoffl.mybot.backup.SessionBackup
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.monitor.DiskMonitor
import com.zoffl.mybot.device.DeviceControl
import java.io.File
import com.zoffl.mybot.settings.ProviderContextBinding

class MainActivity : ComponentActivity() {
    private var session by mutableStateOf<ProjectSessions?>(null)
    private val providerContext = ProviderContextBinding()
    private var bound = false
    private lateinit var providers: ProviderModelsClient
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            session = (service as SessionService.SessionBinder).session
            val projectSession = checkNotNull(session)
            providerContext.bind { projectSession.providerContext() }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            providerContext.disconnect()
            session = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        startForegroundService(Intent(this, SessionService::class.java))

        val preferences = getPreferences(MODE_PRIVATE)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !preferences.getBoolean("notification-permission-requested", false)) {
            preferences.edit().putBoolean("notification-permission-requested", true).apply()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        providers = ProviderModelsClient(application,
            context = providerContext::current,
        )
        val backupSettings = BackupSettings(noBackupFilesDir)
        val monitor = ProcessMonitor()
        val diskMonitor = DiskMonitor(dataDir, listOf(File(applicationInfo.sourceDir)) +
            applicationInfo.splitSourceDirs.orEmpty().map(::File) + File(applicationInfo.nativeLibraryDir))
        val appVersion = packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName
        setContent {
            val currentSession = session
            val state = currentSession?.state?.collectAsState()?.value ?: ChatState()
            App(
                deviceControlConnected = DeviceControl.connected.collectAsState().value,
                onDeviceControlSettings = { startActivity(Intent(this, com.zoffl.mybot.ui.adb.AdbSetupActivity::class.java)) },
                appName = getString(R.string.app_name),
                state = state,
                onSend = { currentSession?.send(it) },
                onSendImages = { prompt, images -> currentSession?.send(prompt, images) ?: false },
                onLoadOlder = { currentSession?.loadOlder() },
                loadProviders = providers::load,
                queryProviders = providers::query,
                refreshProviders = providers::refresh,
                providerCatalog = providers.catalog.collectAsState().value,
                providerFailure = providers.failure.collectAsState().value,
                cancelProviderRefresh = providers::cancelRefresh,
                releaseProviders = providers::releaseScreen,
                loginProvider = providers::login,
                setDefaultModel = providers::setDefault,
                selectModel = { model, persist -> checkNotNull(currentSession).selectModel(model, persist) },
                providerAuth = providers.auth.collectAsState().value,
                respondToAuth = providers::respond,
                cancelAuth = providers::cancelAuth,
                loadMonitor = monitor::load,
                appVersion = appVersion,
                loadDiskUsage = diskMonitor::load,
                loadBackup = backupSettings::load,
                saveBackup = backupSettings::save,
                onBackup = {
                    val sessions = checkNotNull(currentSession)
                    sessions.backup { projects ->
                        SessionBackup(application).upload(backupSettings.load(), projects, sessions.chatSessionId)
                    }
                },
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) },
                projects = currentSession?.projects?.collectAsState()?.value ?: ProjectsState(),
                onSelectProject = { checkNotNull(currentSession).select(it) },
                onCreateProject = { name, folder -> checkNotNull(currentSession).create(name, folder) },
                onClearProject = { checkNotNull(currentSession).clear() },
            )
        }
    }

    override fun onDestroy() {
        providers.close()
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        com.zoffl.mybot.schedule.ScheduleTasks.get(this).restore()
        val intent = Intent(this, SessionService::class.java)
        bound = bindService(intent, connection, BIND_AUTO_CREATE)
        if (!bound) providerContext.disconnect()
    }

    override fun onStop() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        session = null
        super.onStop()
    }
}

@Preview
@Composable
fun AppAndroidPreview() {
    ChatScreen(ChatState(), {})
}
