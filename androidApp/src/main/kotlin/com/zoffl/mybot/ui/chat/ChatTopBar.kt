package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.R
import com.zoffl.mybot.BuildConfig

@Composable
fun ChatUiState.ChatTopBar(
    onBack: () -> Unit,
    onStop: () -> Unit,
    onClear: () -> Unit,
) {
    val state = topBar
    val shape = RoundedCornerShape(8.dp)
    val container = MaterialTheme.colorScheme.surfaceContainer
    val background = MaterialTheme.colorScheme.background
    val statusStyle = MaterialTheme.typography.labelSmall
    val statusMessage = state.activityMessage?.takeIf { state.activity != PiActivity.Idle }.orEmpty()
    Column(
        Modifier.fillMaxWidth().drawBehind {
            val fadeHeight = size.height + 44.dp.toPx()
            drawRect(
                Brush.verticalGradient(
                    0f to background.copy(alpha = 0.9f),
                    0.4f to background.copy(alpha = 0.75f),
                    1f to background.copy(alpha = 0f),
                    endY = fadeHeight,
                ),
                size = Size(size.width, fadeHeight),
            )
        }.statusBarsPadding().padding(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(shape = shape, color = container, shadowElevation = 2.dp) {
                IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    state.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleLarge,
                )
                Row(Modifier.fillMaxWidth().heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (statusMessage.isNotEmpty()) {
                        PiStatus(state.activity, state.thinkingLevel, modifier = Modifier.size(20.dp).clearAndSetSemantics {}, activityMessage = statusMessage)
                    }
                    Text(
                        statusMessage,
                        modifier = if (statusMessage.isEmpty()) Modifier.clearAndSetSemantics {} else Modifier.semantics {
                            contentDescription = "${BuildConfig.APP_NAME} status: $statusMessage"
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = statusStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (history.phase == ChatPhase.Responding) {
                Surface(shape = shape, color = MaterialTheme.colorScheme.errorContainer, shadowElevation = 2.dp) {
                    IconButton(onClick = onStop, enabled = canStopChat(), modifier = Modifier.size(48.dp),
                        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer)) {
                        Icon(painterResource(R.drawable.ic_chat_stop), contentDescription = "Stop")
                    }
                }
            } else {
                Surface(shape = shape, color = container, shadowElevation = 2.dp) {
                    IconButton(onClick = onClear, enabled = canClearChat(), modifier = Modifier.size(48.dp)) {
                        Icon(painterResource(R.drawable.ic_chat_clear), contentDescription = "Clear")
                    }
                }
            }
        }
        val banner = context.openingError ?: requests.error ?: context.scheduledRuns.takeIf { it > 0 }
            ?.let { "$it scheduled task${if (it == 1) "" else "s"}" }
        banner?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}
