package com.zoffl.mybot

import com.zoffl.mybot.service.SessionService

import com.zoffl.mybot.util.handleFailure
import android.widget.Toast
import android.app.NotificationManager
import android.os.Build
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.zoffl.mybot.service.adb.AdbPairingService
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupActions
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.ui.Destination
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.koin.androidx.viewmodel.ext.android.viewModel
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.settings.ProviderModelsClient

class MainActivity(
    private val schedules: ScheduleTasks,
    private val providers: ProviderModelsClient,
    private val permissions: AppPermissions,
) : ComponentActivity() {
    private val adbSetupModel by viewModel<AdbSetupViewModel>()

    private val pendingNavigation = Channel<Destination.Chat>(Channel.UNLIMITED)
    private val navigationRequests = pendingNavigation.receiveAsFlow()

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        adbSetupModel.bind(AdbSetupActions(
            notificationsEnabled = { getSystemService(NotificationManager::class.java).areNotificationsEnabled() },
            localNetworkGranted = { Build.VERSION.SDK_INT < 37 || checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED },
            startPairing = { startForegroundService(Intent(this, AdbPairingService::class.java).setAction(AdbPairingService.START)) },
        ))
        if (savedInstanceState == null) {
            UserNotifications.notificationProjectFolder(intent)?.let { pendingNavigation.trySend(Destination.Chat(it)) }
        }

        setContent {
            App(
                adbSetupModel = adbSetupModel,
                navigationRequests = navigationRequests,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        UserNotifications.notificationProjectFolder(intent)?.let { pendingNavigation.trySend(Destination.Chat(it)) }
    }

    override fun onResume() {
        super.onResume()
        permissions.refresh()
    }

    override fun onStart() {
        super.onStart()
        providers.setUiVisible(true)
        schedules.resume().handleFailure { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        startService(Intent(this, SessionService::class.java))
    }

    override fun onStop() {
        providers.setUiVisible(false)
        super.onStop()
    }
}
