package com.zoffl.mybot.ui.chat

import androidx.compose.runtime.Composable
import com.zoffl.mybot.chat.SendChatImages
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject

@Composable
internal fun ChatRoute(
    projectId: String?,
    onSend: (String) -> Unit,
    onBack: () -> Unit,
    onClear: () -> Unit,
    onLoadOlder: () -> Unit,
    onSendImages: SendChatImages?,
    appStateService: AppStateService = koinInject(),
) {
    ChatScreen(onSend, onBack, onClear, onLoadOlder, onSendImages, projectId, appStateService)
}
