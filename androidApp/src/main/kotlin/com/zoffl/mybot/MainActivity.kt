package com.zoffl.mybot

import com.zoffl.mybot.util.handleFailure
import android.widget.Toast
import android.Manifest
import android.app.NotificationManager
import android.os.Build
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.zoffl.mybot.ui.adb.AdbPairingService
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupActions
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.ui.Destination
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.koin.androidx.viewmodel.ext.android.viewModel
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.settings.ProviderModelsClient

class MainActivity(
    private val schedules: ScheduleTasks,
    private val providers: ProviderModelsClient,
) : ComponentActivity() {
    private val adbSetupModel by viewModel<AdbSetupViewModel>()
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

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
            UserNotifications.notificationProjectId(intent)?.let { pendingNavigation.trySend(Destination.Chat(it)).getOrThrow() }
        }

        val preferences = getPreferences(MODE_PRIVATE)
        val startupPermissions = buildMap {
            put(Manifest.permission.POST_NOTIFICATIONS, "notification-permission-requested")
            if (Build.VERSION.SDK_INT >= 37) put("android.permission.ACCESS_LOCAL_NETWORK", "local-network-permission-requested")
        }
        val missingPermissions = startupPermissions.filter { (permission, requestedKey) ->
            checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED && !preferences.getBoolean(requestedKey, false)
        }
        if (missingPermissions.isNotEmpty()) {
            preferences.edit { missingPermissions.values.forEach { putBoolean(it, true) } }
            permissions.launch(missingPermissions.keys.toTypedArray())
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
        UserNotifications.notificationProjectId(intent)?.let { pendingNavigation.trySend(Destination.Chat(it)).getOrThrow() }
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
