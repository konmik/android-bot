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
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.device.HiddenApps
import kotlinx.coroutines.launch

class AdbSetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        HiddenApps.start(this)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                val connected by HiddenApps.connected.collectAsState()
                val enabled by HiddenApps.enabled.collectAsState()
                val pairingStatus by AdbPairingService.status.collectAsState()
                var status by rememberSaveable { mutableStateOf("") }
                val scope = rememberCoroutineScope()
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
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                        .verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("Android debugging", style = MaterialTheme.typography.headlineSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(12.dp).background(if (connected) Color(0xFF22C55E) else Color(0xFFEF4444), CircleShape))
                            Text(if (connected) "Connected" else if (enabled) "Waiting for Wireless debugging" else "Disconnected",
                                style = MaterialTheme.typography.titleMedium)
                        }
                        Text("Enable Developer options and Wireless debugging. Choose Pair device with pairing code. " +
                            "Keep the code dialog open, pull down notifications, and enter its six digits in MyBot's pairing notification.")
                        Text("The app finds the ports and connects automatically. Device control stays on this phone.")
                        Button(onClick = {
                            val needed = buildList {
                                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                                    add(Manifest.permission.POST_NOTIFICATIONS)
                                if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED)
                                    add("android.permission.ACCESS_LOCAL_NETWORK")
                            }
                            if (needed.isEmpty()) startPairing() else permissions.launch(needed.toTypedArray())
                        }, enabled = !connected) { Text("Start pairing") }
                        Button(onClick = {
                            stopService(Intent(this@AdbSetupActivity, AdbPairingService::class.java))
                            scope.launch { HiddenApps.disconnect(); status = "Disconnected." }
                        }) { Text("Disconnect") }
                        if (status.isNotEmpty()) Text(status)
                        else if (pairingStatus.isNotEmpty()) Text(pairingStatus)
                        Button(onClick = { finish() }) { Text("Done") }
                    }
                }
            }
        }
    }
}
