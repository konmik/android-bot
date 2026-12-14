package com.zoffl.mybot

import com.zoffl.mybot.service.SessionService

import com.zoffl.mybot.util.handleFailure
import android.widget.Toast
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.ui.Destination
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.AppVisibility

class MainActivity(
    private val schedules: ScheduleTasks,
    private val visibility: AppVisibility,
) : ComponentActivity() {
    private val pendingNavigation = Channel<Destination.Chat>(Channel.UNLIMITED)
    private val navigationRequests = pendingNavigation.receiveAsFlow()

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            UserNotifications.notificationProjectFolder(intent)?.let { pendingNavigation.trySend(Destination.Chat(it)) }
        }

        setContent {
            App(navigationRequests = navigationRequests)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        UserNotifications.notificationProjectFolder(intent)?.let { pendingNavigation.trySend(Destination.Chat(it)) }
    }

    override fun onStart() {
        super.onStart()
        visibility.setVisible(true)
        schedules.resume().handleFailure { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        startService(Intent(this, SessionService::class.java))
    }

    override fun onStop() {
        visibility.setVisible(false)
        super.onStop()
    }
}
