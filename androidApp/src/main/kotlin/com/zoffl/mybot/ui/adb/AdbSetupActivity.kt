package com.zoffl.mybot.ui.adb

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupDestination
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupActions
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupScreen
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.mybot.ui.theme.systemColorScheme
import org.koin.android.ext.android.get
import kotlinx.coroutines.launch
import com.zoffl.mybot.ui.AppStateService

class AdbSetupActivity : ComponentActivity() {
    private val model by viewModels<AdbSetupViewModel> {
        viewModelFactory {
            initializer {
                AdbSetupViewModel(createSavedStateHandle(), get(), HiddenApps.enabled, AdbPairingService.status)
            }
        }
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        model.permissionsReturned(results.values.all { it })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        HiddenApps.start(this)
        val service = get<AppStateService>()
        lifecycleScope.launch {
            HiddenApps.connected.collect { connected ->
                service.update { it.copy(deviceControlConnected = connected) }
            }
        }
        model.bind(AdbSetupActions(
            missingPermissions = {
                model.requiredPermissions(
                    notificationsGranted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
                    localNetworkGranted = Build.VERSION.SDK_INT < 37 || checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED,
                )
            },
            requestPermissions = { permissions.launch(it.toTypedArray()) },
            notificationsEnabled = { getSystemService(NotificationManager::class.java).areNotificationsEnabled() },
            startPairing = { startForegroundService(Intent(this, AdbPairingService::class.java).setAction(AdbPairingService.START)) },
        ))
        setContent {
            MaterialTheme(colorScheme = systemColorScheme()) {
                NavDisplay(
                    backStack = rememberNavBackStack(AdbSetupDestination),
                    onBack = { finish() },
                    entryProvider = entryProvider {
                        entry<AdbSetupDestination> { AdbSetupScreen(onDone = { finish() }, model = model) }
                    },
                )
            }
        }
    }
}
