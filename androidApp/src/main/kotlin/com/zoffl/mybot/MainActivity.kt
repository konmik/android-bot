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
import androidx.core.content.edit
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.compose.ui.tooling.preview.Preview
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.chat.ChatScreen
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.settings.BackupSettings
import com.zoffl.mybot.backup.SessionBackup
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.monitor.DiskMonitor
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.notifications.UserNotifications
import com.zoffl.mybot.ui.ChatNavigationRequest
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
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

        val backupSettings = BackupSettings(noBackupFilesDir)
        val screenCredentials = com.zoffl.mybot.settings.ScreenCredentials.get(this)
        val schedules = com.zoffl.mybot.schedule.ScheduleTasks.get(this)
        val transcripts = com.zoffl.mybot.schedule.RunTranscript(applicationContext)
        val monitor = ProcessMonitor()
        val diskMonitor = DiskMonitor(dataDir, listOf(File(applicationInfo.sourceDir)) +
            applicationInfo.splitSourceDirs.orEmpty().map(::File) + File(applicationInfo.nativeLibraryDir))
        val appVersion = packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName
        setContent {
            val currentBinding by binding.collectAsState()
            val currentSession = currentBinding?.session
            val providers = currentBinding?.providers
            val state = currentSession?.state?.collectAsState()?.value ?: ChatState()
            App(
                scheduledRuns = schedules.runs.collectAsState().value,
                loadRunTranscript = { run, before -> transcripts.read(run, before) },
                credentialStatus = screenCredentials.status.collectAsState().value,
                saveScreenCredential = screenCredentials::save,
                removeScreenCredential = screenCredentials::remove,
                deviceControlConnected = DeviceControl.connected.collectAsState().value,
                onDeviceControlSettings = { startActivity(Intent(this, com.zoffl.mybot.ui.adb.AdbSetupActivity::class.java)) },
                appName = getString(R.string.app_name),
                state = state,
                onSend = { currentSession?.send(it) },
                onSendImages = { prompt, images -> currentSession?.send(prompt, images) ?: false },
                onLoadOlder = { currentSession?.loadOlder() },
                loadProviders = { awaitBinder().providers.load() },
                queryProviders = { awaitBinder().providers.query(it) },
                refreshProviders = { awaitBinder().providers.refresh() },
                providerCatalog = providers?.catalog?.collectAsState()?.value,
                providerFailure = providers?.failure?.collectAsState()?.value,
                cancelProviderRefresh = { providers?.cancelRefresh() },
                releaseProviders = { providers?.releaseScreen() },
                loginProvider = { provider, method -> awaitBinder().providers.login(provider, method) },
                setDefaultModel = { awaitBinder().providers.setDefault(it) },
                selectModel = { model, persist -> checkNotNull(currentSession).selectModel(model, persist) },
                providerAuth = providers?.auth?.collectAsState()?.value ?: ProviderAuthState(),
                respondToAuth = { request, value -> providers?.respond(request, value) },
                cancelAuth = { providers?.cancelAuth() },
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
                chatRequest = chatRequest.takeIf { currentSession != null },
                onChatRequestHandled = { id -> if (chatRequest?.id == id) chatRequest = null },
            )
        }
    }

    private suspend fun awaitBinder(): SessionService.SessionBinder = binding.filterNotNull().first()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        chatRequest = UserNotifications.chatRequest(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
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
        com.zoffl.mybot.schedule.ScheduleTasks.get(this).restore()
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
    ChatScreen(ChatState(), {})
}
