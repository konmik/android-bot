package com.zoffl.mybot.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

val ButtonFrameWidth = 0.75.dp

@Composable
fun buttonFrameBorder(enabled: Boolean = true): BorderStroke = BorderStroke(
    ButtonFrameWidth,
    MaterialTheme.colorScheme.outline.copy(alpha = if (enabled) 0.24f else 0.12f),
)

@Composable
fun AppOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = ButtonDefaults.outlinedShape,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        border = buttonFrameBorder(enabled),
        contentPadding = contentPadding,
        content = content,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LoadingButtonContent(
    loading: Boolean,
    testTag: String = "loading-layer",
    content: @Composable () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AnimatedVisibility(
            visible = loading,
            enter = fadeIn() + scaleIn() + expandHorizontally(expandFrom = Alignment.CenterHorizontally, clip = false),
            exit = fadeOut() + scaleOut() + shrinkHorizontally(shrinkTowards = Alignment.CenterHorizontally, clip = false),
        ) {
            LoadingIndicator(
                modifier = Modifier.padding(end = 8.dp).size(20.dp).testTag(testTag),
                color = if (loading) MaterialTheme.colorScheme.primary else LocalContentColor.current,
            )
        }
        content()
    }
}

@Composable
fun AppIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    OutlinedIconButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        colors = IconButtonDefaults.outlinedIconButtonColors(),
        border = buttonFrameBorder(enabled),
        content = content,
    )
}
