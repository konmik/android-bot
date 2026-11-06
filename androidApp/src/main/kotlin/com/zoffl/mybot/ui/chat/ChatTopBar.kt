package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.chat.ThinkingLevel

@Composable
fun ChatTopBar(
    activity: PiActivity,
    activityMessage: String?,
    thinkingLevel: ThinkingLevel,
    title: String,
    notice: String?,
    onBack: () -> Unit,
    responding: Boolean,
    canStop: Boolean,
    canClear: Boolean,
    onStop: () -> Unit,
    onClear: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    val container = MaterialTheme.colorScheme.surfaceContainer
    val background = MaterialTheme.colorScheme.background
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
            Text(
                title,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleLarge,
            )
            if (responding) {
                Surface(shape = shape, color = container, shadowElevation = 2.dp) {
                    TextButton(onClick = onStop, enabled = canStop) { Text("Stop") }
                }
            }
            Surface(shape = shape, color = container, shadowElevation = 2.dp) {
                TextButton(onClick = onClear, enabled = canClear) { Text("Clear") }
            }
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                if (activity != PiActivity.Idle) {
                    Surface(shape = shape, color = container, shadowElevation = 2.dp) {
                        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            PiStatus(activity, thinkingLevel, activityMessage = activityMessage)
                        }
                    }
                }
            }

        }
        notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}
