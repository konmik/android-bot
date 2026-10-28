package com.zoffl.mybot.ui.chat

import androidx.compose.runtime.Composable
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject

@Composable
internal fun ChatRoute(
    destination: com.zoffl.mybot.ui.Destination.Chat,
    onBack: () -> Unit,
    onClear: () -> Unit,
    appStateService: AppStateService = koinInject(),
    actions: ChatActions = koinInject(),
) {
    ChatScreen(onBack, onClear, destination, appStateService, actions)
}
