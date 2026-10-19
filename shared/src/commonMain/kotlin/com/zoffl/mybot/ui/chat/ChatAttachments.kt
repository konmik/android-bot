package com.zoffl.mybot.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.zoffl.mybot.chat.ChatImage

@Composable
expect fun AttachmentPicker(sessionId: String?, enabled: Boolean, onImage: (ChatImage) -> Unit, onBusy: (Boolean) -> Unit)

@Composable
expect fun ChatImagePreview(image: ChatImage, modifier: Modifier = Modifier)
