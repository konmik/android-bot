package com.zoffl.android.bot.ui.chat

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs

enum class ChatFadeEdge { Top, Bottom }

fun Modifier.chatEdgeFade(
    edge: ChatFadeEdge,
    background: Color,
    contentPadding: Dp = 0.dp,
): Modifier = drawWithCache {
    val height = size.height.toDp()
    val padding = contentPadding.roundToPx().toDp().coerceIn(0.dp, height)
    val contentHeight = height - padding
    val fadeDistance = 44.dp
    val fadeHeight = contentHeight + fadeDistance
    val fromTop = edge == ChatFadeEdge.Top
    val edgeY = if (fromTop) 0f else size.height
    val transparentY = if (fromTop) fadeHeight.toPx() else (padding - fadeDistance).toPx()
    val brush = Brush.verticalGradient(
        0f to background.copy(alpha = 0.9f),
        (contentHeight / fadeHeight) to background.copy(alpha = 0.75f),
        1f to background.copy(alpha = 0f),
        startY = edgeY,
        endY = transparentY,
    )
    val topLeft = Offset(0f, minOf(edgeY, transparentY))
    val rectSize = Size(size.width, abs(transparentY - edgeY))
    onDrawBehind {
        drawRect(brush, topLeft = topLeft, size = rectSize)
    }
}
