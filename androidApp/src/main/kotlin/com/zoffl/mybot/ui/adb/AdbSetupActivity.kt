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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupConnection
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupScreen
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupStatusKind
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
                var status by rememberSaveable { mutableStateOf("") }
                fun startPairing() {
                    if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
                        status = "Allow notifications to enter the pairing code while Settings is open."
                        return
                    }
                    status = ""
                    startForegroundService(Intent(this@AdbSetupActivity, AdbPairingService::class.java).setAction(AdbPairingService.START))
                }
                val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
                    if (results.values.all { it }) startPairing()
                    else status = "Allow notifications and local network access to pair this phone."
                }
                AdbSetupScreen(
                    connection = when {
                        connected -> AdbSetupConnection.Connected
                        enabled -> AdbSetupConnection.Waiting
                        else -> AdbSetupConnection.Disconnected
                    },
                    status = status.ifEmpty { if (pairingStatus.showOnScreen) pairingStatus.message else "" },
                    onStartPairing = {
                        val needed = buildList {
                            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                                add(Manifest.permission.POST_NOTIFICATIONS)
                            if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED)
                                add("android.permission.ACCESS_LOCAL_NETWORK")
                        }
                        if (needed.isEmpty()) startPairing() else permissions.launch(needed.toTypedArray())
                    },
                    onDone = { finish() },
                    statusKind = if (status.isNotEmpty()) AdbSetupStatusKind.Error else pairingStatus.kind,
                )
            }
        }
    }
}
