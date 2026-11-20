package com.zoffl.mybot.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag

@Composable
fun ContentReloadProgress(loading: Boolean, modifier: Modifier = Modifier) {
    if (loading) LinearProgressIndicator(modifier.fillMaxWidth().testTag("content-reload-progress"))
}

@Composable
fun LoadingLayer(loading: Boolean, modifier: Modifier = Modifier.fillMaxSize(), backgroundColor: Color = MaterialTheme.colorScheme.background) {
    AnimatedVisibility(
        visible = loading,
        modifier = modifier,
        enter = EnterTransition.None,
        exit = fadeOut(tween(200)),
    ) {
        Box(
            Modifier.fillMaxSize()
                .background(backgroundColor)
                .testTag("loading-layer")
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator()
        }
    }
}
