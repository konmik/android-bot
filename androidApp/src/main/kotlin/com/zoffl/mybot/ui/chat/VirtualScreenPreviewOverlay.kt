package com.zoffl.mybot.ui.chat

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.device.VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION
import com.zoffl.mybot.stateful.device.VirtualScreenPreviewState
import com.zoffl.mybot.ui.components.buttonFrameBorder
import kotlin.math.sqrt

fun computeVirtualScreenPreviewDp(
    screenWidthDp: Float,
    screenHeightDp: Float,
    frameWidth: Int?,
    frameHeight: Int?,
    maxWidthDp: Float,
    maxHeightDp: Float,
): Pair<Float, Float> {
    val safeScreenWidth = screenWidthDp.coerceAtLeast(1f)
    val safeScreenHeight = screenHeightDp.coerceAtLeast(1f)
    val safeMaxWidth = maxWidthDp.coerceAtLeast(1f)
    val safeMaxHeight = maxHeightDp.coerceAtLeast(1f)
    val aspectRatio = if (frameWidth != null && frameHeight != null && frameWidth > 0 && frameHeight > 0) {
        frameWidth.toFloat() / frameHeight.toFloat()
    } else {
        safeScreenWidth / safeScreenHeight
    }
    val targetArea = safeScreenWidth * safeScreenHeight * VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION.toFloat()
    val rawHeight = sqrt(targetArea / aspectRatio)
    val rawWidth = rawHeight * aspectRatio
    val clampScale = minOf(1f, safeMaxWidth / rawWidth, safeMaxHeight / rawHeight)
    return (rawWidth * clampScale) to (rawHeight * clampScale)
}

@Composable
fun VirtualScreenPreviewOverlay(
    state: VirtualScreenPreviewState,
    maxWidth: Dp,
    maxHeight: Dp,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val metrics = LocalResources.current.displayMetrics
    val screenWidthDp = with(density) { metrics.widthPixels.toDp().value }
    val screenHeightDp = with(density) { metrics.heightPixels.toDp().value }
    val frame = state as? VirtualScreenPreviewState.Frame
    val (previewWidthDp, previewHeightDp) = computeVirtualScreenPreviewDp(
        screenWidthDp = screenWidthDp,
        screenHeightDp = screenHeightDp,
        frameWidth = frame?.width,
        frameHeight = frame?.height,
        maxWidthDp = maxWidth.value,
        maxHeightDp = maxHeight.value,
    )
    AnimatedVisibility(
        visible = state !is VirtualScreenPreviewState.Hidden,
        modifier = modifier,
        enter = fadeIn(),
        exit = fadeOut(),
    ) {
        Surface(
            modifier = Modifier
                .size(previewWidthDp.dp, previewHeightDp.dp)
                .semantics { contentDescription = "Virtual screen preview panel" },
            shape = RoundedCornerShape(10.dp),
            shadowElevation = 6.dp,
            border = buttonFrameBorder(),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            when (state) {
                VirtualScreenPreviewState.Hidden -> Unit
                is VirtualScreenPreviewState.Frame -> {
                    val bitmap = remember(state.revision) { decodePreviewBitmap(state.jpegBase64) }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = "Virtual screen preview frame",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        PreviewPlaceholder("Virtual screen inactive")
                    }
                }
                VirtualScreenPreviewState.Inactive -> PreviewPlaceholder("Virtual screen inactive")
                VirtualScreenPreviewState.Disconnected -> PreviewPlaceholder("Device control disconnected")
            }
        }
    }
}

@Composable
private fun PreviewPlaceholder(text: String) {
    Box(
        modifier = Modifier.fillMaxSize().padding(8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

private fun decodePreviewBitmap(jpegBase64: String): ImageBitmap? = try {
    val bytes = Base64.decode(jpegBase64, Base64.DEFAULT)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
} catch (_: IllegalArgumentException) {
    null
}
