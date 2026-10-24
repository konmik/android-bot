package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.chat.CompactionReason
import com.zoffl.mybot.chat.PiActivity
import com.zoffl.mybot.chat.ThinkingLevel
import kotlinx.coroutines.delay

private const val SpinnerFrames = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"

@Composable
fun PiStatus(
    activity: PiActivity,
    thinkingLevel: ThinkingLevel,
    modifier: Modifier = Modifier,
    dark: Boolean = isSystemInDarkTheme(),
    loading: Boolean = false,
) {
    if (activity == PiActivity.Idle && !loading) return
    var frame by remember(activity) { mutableIntStateOf(0) }
    var seconds by remember(activity) {
        mutableLongStateOf(if (activity is PiActivity.Retrying) activity.remainingSeconds else 0)
    }
    LaunchedEffect(activity) {
        while (true) {
            delay(80)
            frame = (frame + 1) % SpinnerFrames.length
        }
    }
    LaunchedEffect(activity) {
        if (activity is PiActivity.Retrying) {
            while (seconds > 0) {
                delay(1000)
                seconds = activity.remainingSeconds
            }
        }
    }
    val label = when (activity) {
        PiActivity.Idle -> "Loading"
        PiActivity.Working -> "Working"
        PiActivity.BranchSummary -> "Summarizing branch..."
        is PiActivity.Compacting -> when (activity.reason) {
            CompactionReason.Manual -> "Compacting context..."
            CompactionReason.Threshold -> "Auto-compacting..."
            CompactionReason.Overflow -> "Context overflow detected, Auto-compacting..."
        }
        is PiActivity.Retrying -> "Retrying (${activity.attempt}${activity.maxAttempts?.let { "/$it" }.orEmpty()}) in ${seconds}s..."
    }
    val thinkingColors = if (dark) {
        listOf(0xFF6C767B, 0xFF68808D, 0xFF5489A4, 0xFF6185CC, 0xFF9776E5, 0xFFDE54C1, 0xFFFE5462)
    } else {
        listOf(0xFFC2C8CA, 0xFFB5C4CB, 0xFF9FC2D5, 0xFFA2B7E0, 0xFFB5A5E8, 0xFFE585CD, 0xFFFE7479)
    }
    val thinkingColor = Color(thinkingColors[thinkingLevel.ordinal])
    val spinnerColor = when (activity) {
        is PiActivity.Retrying -> Color(if (dark) 0xFFCD9A22 else 0xFF8F6802)
        PiActivity.BranchSummary -> Color(if (dark) 0xFFA798D7 else 0xFF7459B4)
        else -> thinkingColor
    }
    Canvas(modifier.size(24.dp).clearAndSetSemantics { contentDescription = "Pi status: $label" }) {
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
