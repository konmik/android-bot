package com.zoffl.mybot.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

@Composable
fun ContentReloadProgress(loading: Boolean, modifier: Modifier = Modifier) {
    if (loading) LinearProgressIndicator(modifier.fillMaxWidth().testTag("content-reload-progress"))
}

@Composable
fun LoadingLayer(loading: Boolean, modifier: Modifier = Modifier.fillMaxWidth()) {
    AnimatedVisibility(
        visible = loading,
        modifier = modifier,
        enter = EnterTransition.None,
        exit = fadeOut(tween(200)),
    ) {
        LinearProgressIndicator(Modifier.fillMaxWidth().testTag("loading-layer"))
    }
}
