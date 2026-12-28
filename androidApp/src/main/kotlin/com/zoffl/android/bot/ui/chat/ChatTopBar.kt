package com.zoffl.android.bot.ui.chat

import android.view.Surface
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.runtime.ThinkingLevel
import com.zoffl.android.bot.stateful.device.VirtualScreenPreviewState
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.components.buttonFrameBorder
import com.zoffl.android.bot.util.UiText

@Composable
private fun chatTopBarBanner(requestError: UiText?, scheduledRuns: Int): String? {
    if (requestError != null) return requestError.asString()
    if (scheduledRuns <= 0) return null
    return pluralStringResource(R.plurals.chat_scheduled_tasks, scheduledRuns, scheduledRuns)
}

@Composable
fun ChatTopBar(
    state: ChatTopBarState,
    stopEnabled: Boolean,
    clearEnabled: Boolean,
    requestError: UiText?,
    onBack: () -> Unit,
    onTogglePreview: () -> Unit,
    onAttachPreviewSurface: (Surface) -> Unit,
    onDetachPreviewSurface: (Surface) -> Unit,
    onStop: () -> Unit,
    onClear: () -> Unit,
    onReport: () -> Unit = {},
) {
    val background = MaterialTheme.colorScheme.background
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth()
                .chatEdgeFade(ChatFadeEdge.Top, background)
                .statusBarsPadding()
                .padding(start = 10.dp, top = 10.dp, end = 10.dp, bottom = 4.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ChatTopBarButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                }
                ChatTopBarTitle(state = state, modifier = Modifier.weight(1f))
                ChatTopBarActions(
                    state = state,
                    stopEnabled = stopEnabled,
                    clearEnabled = clearEnabled,
                    onTogglePreview = onTogglePreview,
                    onStop = onStop,
                    onClear = onClear,
                    onReport = onReport,
                )
            }
            chatTopBarBanner(requestError, state.scheduledRuns)?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium)
            }
        }
        VirtualScreenPreviewPopup(
            virtualScreenPreview = state.virtualScreenPreview,
            onAttachSurface = onAttachPreviewSurface,
            onDetachSurface = onDetachPreviewSurface,
        )
    }
}

@Composable
private fun ChatTopBarTitle(state: ChatTopBarState, modifier: Modifier) {
    Column(modifier) {
        Text(
            state.title.asString(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleLarge,
        )
        ChatModelSubtitle(state.modelName, state.thinkingLevel)
    }
}

@Composable
private fun ChatModelSubtitle(modelName: String?, thinkingLevel: ThinkingLevel) {
    val subtitleStyle = MaterialTheme.typography.bodySmall
    val subtitleColor = MaterialTheme.colorScheme.onSurfaceVariant
    var lastModelSubtitle by remember { mutableStateOf(modelName?.let { it to thinkingLevel }) }
    modelName?.let { lastModelSubtitle = it to thinkingLevel }
    Box(
        modifier = Modifier.fillMaxWidth().heightIn(min = 20.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        AnimatedVisibility(
            visible = modelName != null,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(120)),
        ) {
            lastModelSubtitle?.let { (name, level) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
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
                        level.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = subtitleStyle,
                        color = subtitleColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatTopBarActions(
    state: ChatTopBarState,
    stopEnabled: Boolean,
    clearEnabled: Boolean,
    onTogglePreview: () -> Unit,
    onStop: () -> Unit,
    onClear: () -> Unit,
    onReport: () -> Unit,
) {
    val previewVisible = state.virtualScreenPreview !is VirtualScreenPreviewState.Hidden
    val previewColor = if (previewVisible) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state.hasAssistantMessages) {
            ChatTopBarButton(onClick = onReport) {
                Icon(painterResource(R.drawable.ic_chat_report), contentDescription = stringResource(R.string.chat_report_content))
            }
        }
        ChatTopBarButton(
            onClick = onTogglePreview,
            modifier = Modifier.semantics { selected = previewVisible },
            containerColor = previewColor,
        ) {
            Icon(painterResource(R.drawable.ic_virtual_screen), contentDescription = stringResource(R.string.chat_virtual_screen_preview))
        }
        AnimatedContent(
            targetState = state.showStop,
            transitionSpec = {
                (fadeIn(tween(150)) togetherWith fadeOut(tween(120))).using(SizeTransform(clip = false))
            },
            label = "chat-primary-action",
        ) { showStop ->
            if (showStop) {
                ChatTopBarButton(onClick = onStop, enabled = stopEnabled) {
                    Icon(painterResource(R.drawable.ic_chat_stop), contentDescription = stringResource(R.string.chat_stop))
                }
            } else {
                ChatTopBarButton(onClick = onClear, enabled = clearEnabled) {
                    Icon(painterResource(R.drawable.ic_chat_clear), contentDescription = stringResource(R.string.chat_clear))
                }
            }
        }
    }
}

@Composable
private fun VirtualScreenPreviewPopup(
    virtualScreenPreview: VirtualScreenPreviewState,
    onAttachSurface: (Surface) -> Unit,
    onDetachSurface: (Surface) -> Unit,
) {
    val previewVisible = virtualScreenPreview !is VirtualScreenPreviewState.Hidden
    val previewTransition = remember { MutableTransitionState(previewVisible) }
    previewTransition.targetState = previewVisible
    var renderedPreview by remember { mutableStateOf(virtualScreenPreview) }
    if (previewVisible) renderedPreview = virtualScreenPreview
    if (previewTransition.currentState || previewTransition.targetState) {
        Box(Modifier.fillMaxWidth()) {
            Popup(
                alignment = Alignment.TopEnd,
                properties = PopupProperties(focusable = false),
            ) {
                Box(Modifier.padding(end = 14.dp)) {
                    AnimatedVisibility(
                        visibleState = previewTransition,
                        enter = fadeIn(),
                        exit = fadeOut(),
                    ) {
                        VirtualScreenPreviewOverlay(
                            state = renderedPreview,
                            onAttachSurface = onAttachSurface,
                            onDetachSurface = onDetachSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatTopBarButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    CompositionLocalProvider(LocalContentColor provides contentColorFor(containerColor)) {
        OutlinedIconButton(
            onClick = onClick,
            modifier = modifier
                .minimumInteractiveComponentSize()
                .size(40.dp)
                .shadow(2.dp, shape, clip = false),
            enabled = enabled,
            shape = shape,
            colors = IconButtonDefaults.outlinedIconButtonColors(
                containerColor = containerColor,
                disabledContainerColor = containerColor,
            ),
            border = buttonFrameBorder(enabled),
            content = content,
        )
    }
}
