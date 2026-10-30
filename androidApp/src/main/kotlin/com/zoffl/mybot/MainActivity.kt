package com.zoffl.mybot

import com.zoffl.mybot.result.handleFailure
import android.widget.Toast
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
import androidx.activity.enableEdgeToEdge
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.adb.AdbPairingService
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupActions
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.tooling.preview.Preview
import com.zoffl.mybot.ui.chat.ChatContent
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.ui.RuntimeVisibility
import com.zoffl.mybot.notifications.UserNotifications
import com.zoffl.mybot.ui.ChatNavigationRequest
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.platform.LocalContext
import org.koin.android.ext.koin.androidContext
import org.koin.compose.KoinApplicationPreview
import com.zoffl.mybot.di.coroutineModule
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.previewViewModelModule
import com.zoffl.mybot.di.viewModelModule
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.koin.compose.viewmodel.koinViewModel
import com.zoffl.mybot.schedule.ScheduleTasks

class MainActivity(
    private val appState: AppStateService,
    private val schedules: ScheduleTasks,
) : ComponentActivity() {
    companion object {
        const val OPEN_ADB_SETUP = "com.zoffl.mybot.OPEN_ADB_SETUP"
    }

    private val adbSetupModel by viewModel<AdbSetupViewModel>()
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

        val appVersion = packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName
        appState.update { it.copy(appVersion = appVersion) }
        setContent {
            RuntimeVisibility()
            val currentBinding by binding.collectAsState()
            App(
                adbSetupModel = adbSetupModel,
                navigationRequest = navigationRequest,
                onNavigationRequestHandled = { navigationRequest = null },
                chatRequest = chatRequest.takeIf { currentBinding != null },
                onChatRequestHandled = { id -> if (chatRequest?.id == id) chatRequest = null },
            )
        }
    }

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

    override fun onStart() {
        super.onStart()
        if (binding.value?.state?.value?.available == false) {
            binding.value = null
        }
        schedules.resume().handleFailure { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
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
    KoinApplicationPreview(application = {
        androidContext(context)
        modules(coroutineModule(), viewModelModule(), previewViewModelModule(), deviceModule())
    }) {
        PreviewChat()
    }
}

@Composable
private fun PreviewChat(composer: ChatViewModel = koinViewModel()) {
    ChatContent(composerModel = composer)
}
