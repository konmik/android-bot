package com.zoffl.mybot

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

class MainActivity(
    private val notifications: UserNotifications,
    private val schedules: ScheduleTasks,
    private val visibility: AppVisibility,
) : ComponentActivity() {
    private val pendingNavigation = Channel<Destination.Chat>(8, BufferOverflow.DROP_OLDEST)
    private val navigationRequests = pendingNavigation.receiveAsFlow()

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            notifications.notificationProjectFolder(intent)?.let { pendingNavigation.trySend(Destination.Chat(it)) }
        }
        setContent { App(navigationRequests = navigationRequests) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        notifications.notificationProjectFolder(intent)?.let { pendingNavigation.trySend(Destination.Chat(it)) }
    }

    override fun onStart() {
        super.onStart()
        visibility.setVisible(true)
        lifecycleScope.launch { schedules.resume().handleFailure { } }
        startService(Intent().setClassName(this, "com.zoffl.mybot.service.SessionService"))
    }

    override fun onStop() {
        visibility.setVisible(false)
        super.onStop()
    }

    override fun onDestroy() {
        pendingNavigation.close()
        super.onDestroy()
    }
}
