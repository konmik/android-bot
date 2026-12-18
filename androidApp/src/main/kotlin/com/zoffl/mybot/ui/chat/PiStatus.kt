package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.BuildConfig
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.runtime.PiActivity
import com.zoffl.mybot.gateway.runtime.ThinkingLevel

private const val SpinnerFrames = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"

@Composable
fun PiStatus(
    activity: PiActivity,
    thinkingLevel: ThinkingLevel,
    modifier: Modifier = Modifier,
    dark: Boolean = isSystemInDarkTheme(),
    activityMessage: String? = null,
) {
    val label = activityMessage?.takeIf { it.isNotEmpty() } ?: return
    val frame = key(activity) {
        val transition = rememberInfiniteTransition(label = "pi-status")
        val progress by transition.animateFloat(
            initialValue = 0f,
            targetValue = SpinnerFrames.length.toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = SpinnerFrames.length * 80, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "pi-status-frame",
        )
        progress.toInt().coerceIn(0, SpinnerFrames.lastIndex)
    }
    val thinkingColors = if (dark) {
        listOf(0xFF6C767B, 0xFF68808D, 0xFF5489A4, 0xFF6185CC, 0xFF9776E5, 0xFFDE54C1, 0xFFFE5462)
    } else {
        listOf(0xFFC2C8CA, 0xFFB5C4CB, 0xFF9FC2D5, 0xFFA2B7E0, 0xFFB5A5E8, 0xFFE585CD, 0xFFFE7479)
    }
    val thinkingColor = Color(thinkingColors[thinkingLevel.ordinal])
    val spinnerColor = when (activity) {
        is PiActivity.Retrying -> Color(if (dark) 0xFFCD9A22 else 0xFF8F6802)
        else -> thinkingColor
    }
    Canvas(modifier.size(24.dp).clearAndSetSemantics { contentDescription = "${BuildConfig.APP_NAME} status: $label" }) {
        val dots = SpinnerFrames[frame].code - 0x2800
        repeat(6) { dot ->
            if (dots and (1 shl dot) != 0) {
                drawCircle(
                    color = spinnerColor,
                    radius = 1.2.dp.toPx(),
                    center = Offset((9 + dot / 3 * 6).dp.toPx(), (6 + dot % 3 * 6).dp.toPx()),
                )
            }
        }
    }
}
