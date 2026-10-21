package com.zoffl.mybot.ui.adb

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.device.HiddenApps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class AdbSetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        HiddenApps.start(this)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                val connected by HiddenApps.connected.collectAsState()
                var pairingPort by rememberSaveable { mutableStateOf("") }
                var code by rememberSaveable { mutableStateOf("") }
                var port by rememberSaveable {
                    mutableStateOf(getSharedPreferences("adb", MODE_PRIVATE).getInt("port", 0)
                        .takeIf { it > 0 }?.toString().orEmpty())
                }
                var busy by remember { mutableStateOf(false) }
                var status by rememberSaveable { mutableStateOf("") }
                val scope = rememberCoroutineScope()
                fun perform(operation: suspend () -> String) {
                    scope.launch {
                        busy = true
                        status = "Working..."
                        try { status = operation() }
                        catch (error: CancellationException) { throw error }
                        catch (error: Exception) { status = error.message ?: "Android debugging failed." }
                        finally { busy = false }
                    }
                }
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                        .verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("Android debugging", style = MaterialTheme.typography.headlineSmall)
                        Text(if (connected) "Connected" else "Disconnected")
                        Text("Device control uses Android debugging on this phone. Enable Wireless debugging in Developer options. " +
                            "Use split screen to keep the pairing code visible while entering it here. The connection stays on this phone.")
                        Button(onClick = { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }) {
                            Text("Open Developer options")
                        }
                        Text("Choose Pair device with pairing code in Wireless debugging. Enter the port beside the pairing address and its six-digit code.")
                        OutlinedTextField(pairingPort, { pairingPort = it }, label = { Text("Pairing port") },
                            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy)
                        OutlinedTextField(code, { code = it }, label = { Text("Pairing code") },
                            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy)
                        Button(onClick = { perform {
                            HiddenApps.pair(pairingPort.toIntOrNull() ?: error("Enter a valid pairing port."), code)
                            code = ""
                            "Paired. Enter the connection port below."
                        } }, enabled = !busy && !connected) { Text("Pair") }
                        Text("Use the port under IP address and port on the Wireless debugging screen. It differs from the pairing port. Host is 127.0.0.1.")
                        OutlinedTextField(port, { port = it }, label = { Text("Connection port") },
                            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !busy)
                        Button(onClick = { perform {
                            HiddenApps.connect(port.toIntOrNull() ?: error("Enter a valid connection port."))
                            "Connected. Device control is ready."
                        } }, enabled = !busy && !connected) { Text("Connect") }
                        Button(onClick = { perform { HiddenApps.disconnect(); "Disconnected." } },
                            enabled = !busy && connected) { Text("Disconnect") }
                        if (status.isNotEmpty()) Text(status)
                        Button(onClick = { finish() }) { Text("Done") }
                    }
                }
            }
        }
    }
}
