package com.zoffl.mybot.ui.settings

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.LayoutDirection
import androidx.navigation3.ui.NavDisplay

internal fun settingsTransition(layoutDirection: LayoutDirection, pop: Boolean = false): ContentTransform {
    val direction = if ((layoutDirection == LayoutDirection.Ltr) != pop) 1 else -1
    return (fadeIn(tween(300, delayMillis = 75, easing = LinearOutSlowInEasing)) +
        slideInHorizontally(tween(300, delayMillis = 75, easing = LinearOutSlowInEasing)) { direction * it / 5 }) togetherWith
        (fadeOut(tween(75, easing = FastOutLinearInEasing)) +
            slideOutHorizontally(tween(300)) { -direction * it / 5 })
}

internal fun settingsTransitionMetadata(layoutDirection: LayoutDirection): Map<String, Any> =
    NavDisplay.transitionSpec { settingsTransition(layoutDirection) } +
        NavDisplay.popTransitionSpec { settingsTransition(layoutDirection, pop = true) } +
        NavDisplay.predictivePopTransitionSpec { settingsTransition(layoutDirection, pop = true) }
