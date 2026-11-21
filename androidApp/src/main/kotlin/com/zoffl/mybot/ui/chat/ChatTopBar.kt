package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.R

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
    val subtitleStyle = MaterialTheme.typography.bodySmall
    val subtitleColor = MaterialTheme.colorScheme.onSurfaceVariant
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
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    state.modelName?.let { name ->
                        Text(
                            name,
                            modifier = Modifier.weight(1f, fill = false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = subtitleStyle,
                            color = subtitleColor,
                        )
                        Box(Modifier.padding(horizontal = 5.dp).size(3.dp).background(subtitleColor, CircleShape))
                        Text(
                            state.thinkingLevel.name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = subtitleStyle,
                            color = subtitleColor,
                        )
                    }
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
