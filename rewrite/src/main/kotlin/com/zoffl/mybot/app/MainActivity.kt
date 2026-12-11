package com.zoffl.mybot.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.zoffl.mybot.app.ui.AppNavigation
import com.zoffl.mybot.app.ui.theme.systemColorScheme
import com.zoffl.mybot.app.gateway.pi.PiServiceConnection

class MainActivity(private val connection: PiServiceConnection) : ComponentActivity() {
    private val requestNotificationsPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            requestNotificationsIfNeeded()
        }
        setContent {
            MaterialTheme(colorScheme = systemColorScheme()) {
                AppNavigation()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        connection.setAppVisible(true)
    }

    override fun onStop() {
        connection.setAppVisible(false)
        super.onStop()
    }

    private fun requestNotificationsIfNeeded() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestNotificationsPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
