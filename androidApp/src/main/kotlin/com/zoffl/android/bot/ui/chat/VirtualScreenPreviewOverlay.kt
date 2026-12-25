package com.zoffl.android.bot.ui.chat

import android.view.Surface as AndroidSurface
import androidx.compose.foundation.AndroidEmbeddedExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.device.VIRTUAL_SCREEN_PREVIEW_LINEAR_SCALE
import com.zoffl.android.bot.stateful.device.VirtualScreenPreviewState
import com.zoffl.android.bot.ui.components.buttonFrameBorder

private val PreviewWidthFraction = VIRTUAL_SCREEN_PREVIEW_LINEAR_SCALE.toFloat()
private const val DefaultPreviewAspectRatio = 9f / 20f

@Composable
fun VirtualScreenPreviewOverlay(
    state: VirtualScreenPreviewState,
    onAttachSurface: (AndroidSurface) -> Unit,
    onDetachSurface: (AndroidSurface) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state is VirtualScreenPreviewState.Hidden) return
    val currentAttach by rememberUpdatedState(onAttachSurface)
    val currentDetach by rememberUpdatedState(onDetachSurface)
    val active = state as? VirtualScreenPreviewState.Active
    val aspectRatio = if (active != null && active.width > 0 && active.height > 0) {
        active.width.toFloat() / active.height.toFloat()
    } else {
        DefaultPreviewAspectRatio
    }
    val panelDescription = stringResource(R.string.chat_virtual_screen_preview_panel)
    val surfaceDescription = stringResource(R.string.chat_virtual_screen_preview_surface)
    Surface(
        modifier = modifier
            .fillMaxWidth(PreviewWidthFraction)
            .aspectRatio(aspectRatio)
            .semantics { contentDescription = panelDescription },
        shape = RoundedCornerShape(10.dp),
        shadowElevation = 6.dp,
        border = buttonFrameBorder(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Box(Modifier.fillMaxSize()) {
            AndroidEmbeddedExternalSurface(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = surfaceDescription },
            ) {
                onSurface { surface, _, _ ->
                    currentAttach(surface)
                    surface.onDestroyed { currentDetach(surface) }
                }
            }
            when (state) {
                VirtualScreenPreviewState.Hidden -> Unit
                is VirtualScreenPreviewState.Active -> Unit
                VirtualScreenPreviewState.Inactive -> PreviewPlaceholder(stringResource(R.string.chat_virtual_screen_inactive))
                VirtualScreenPreviewState.Disconnected -> PreviewPlaceholder(stringResource(R.string.chat_virtual_screen_disconnected))
            }
        }
    }
}

@Composable
private fun PreviewPlaceholder(text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(8.dp),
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
