package com.zoffl.mybot.ui.adb

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.createSavedStateHandle
import androidx.compose.runtime.getValue
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupScreen
import com.zoffl.mybot.ui.theme.systemColorScheme

class AdbSetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        HiddenApps.start(this)
        setContent {
            MaterialTheme(colorScheme = systemColorScheme()) {
                val connected by HiddenApps.connected.collectAsState()
                val enabled by HiddenApps.enabled.collectAsState()
                val pairingStatus by AdbPairingService.status.collectAsState()
                val model: AdbSetupViewModel = androidx.lifecycle.viewmodel.compose.viewModel {
                    AdbSetupViewModel(createSavedStateHandle())
                }
                val presentation = model.presentation(connected, enabled, pairingStatus)
                fun startPairing() {
                    if (!model.startPairing(getSystemService(NotificationManager::class.java).areNotificationsEnabled())) return
                    startForegroundService(Intent(this@AdbSetupActivity, AdbPairingService::class.java).setAction(AdbPairingService.START))
                }
                val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
                    if (model.permissionsResult(results.values.all { it })) startPairing()
                }
                AdbSetupScreen(
                    connection = presentation.connection,
                    status = presentation.status,
                    onStartPairing = {
                        val needed = model.requiredPermissions(
                            notificationsGranted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
                            localNetworkGranted = Build.VERSION.SDK_INT < 37 || checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED,
                        )
                        if (needed.isEmpty()) startPairing() else permissions.launch(needed.toTypedArray())
                    },
                    onDone = { finish() },
                    statusKind = presentation.kind,
                )
            }
        }
    }
}
