package com.zoffl.mybot

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.zoffl.mybot.gateway.chat.ChatImageLoader
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.chat.LocalChatImageLoader
import com.zoffl.mybot.ui.chat.LocalParsedMarkdownCache
import com.zoffl.mybot.ui.chat.ParsedMarkdownCache
import com.zoffl.mybot.ui.openChatFromNotification
import com.zoffl.mybot.ui.savedAppBackStack
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.launch

class MainActivity(
    private val notifications: UserNotifications,
    private val schedules: ScheduleTasks,
    private val visibility: AppVisibility,
    private val imageLoader: ChatImageLoader,
) : ComponentActivity() {

    private val backStack by savedAppBackStack {
        notifications.notificationProjectFolder(intent)?.let(Destination::Chat)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val stack = backStack
        val loader = imageLoader.imageLoader()
        setContent {
            val markdownCache = remember { ParsedMarkdownCache() }
            CompositionLocalProvider(
                LocalChatImageLoader provides loader,
                LocalParsedMarkdownCache provides markdownCache,
            ) {
                App(backStack = stack)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        notifications.notificationProjectFolder(intent)?.let { folder ->
            backStack.openChatFromNotification(Destination.Chat(folder))
        }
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
}
