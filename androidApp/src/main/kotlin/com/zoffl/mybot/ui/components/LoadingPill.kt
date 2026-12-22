package com.zoffl.mybot.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LoadingPill(
    loading: Boolean,
    modifier: Modifier = Modifier,
    label: String? = null,
    containerColor: Color = Color.Transparent,
    testTag: String = "content-reload-progress",
) {
    AnimatedVisibility(
        visible = loading,
        modifier = modifier,
        enter = EnterTransition.None,
        exit = fadeOut(tween(200)),
    ) {
        Surface(
            modifier = Modifier.testTag(testTag),
            shape = CircleShape,
            color = containerColor,
            border = buttonFrameBorder(),
        ) {
            LoadingPillBody(label) {
                LoadingIndicator(modifier = Modifier.size(20.dp), color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
fun TopBarLoadingSlot(
    loading: Boolean,
    label: String = "Loading",
    reservedLabel: String = label,
    testTag: String = "loading-layer",
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.padding(end = 12.dp),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Surface(
            modifier = Modifier.alpha(0f).clearAndSetSemantics {},
            shape = CircleShape,
            color = Color.Transparent,
            border = buttonFrameBorder(),
        ) {
            LoadingPillBody(reservedLabel) {
                Spacer(Modifier.size(20.dp))
            }
        }
        LoadingPill(loading, label = label, testTag = testTag)
    }
}

@Composable
private fun LoadingPillBody(
    label: String?,
    indicator: @Composable () -> Unit,
) {
    Row(
        Modifier.heightIn(min = 28.dp).padding(start = 7.dp, end = if (label != null) 11.dp else 7.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        indicator()
        if (label != null) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}
