package com.zoffl.mybot.ui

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
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.integerResource
import com.zoffl.mybot.R
import kotlin.math.abs

internal data class NavigationMotion(val durationMillis: Int, val shortDurationMillis: Int, val distance: Float) {
    fun transition(layoutDirection: LayoutDirection, pop: Boolean = false): ContentTransform {
        val direction = if ((layoutDirection == LayoutDirection.Ltr) != pop) 1 else -1
        return (fadeIn(tween(durationMillis, delayMillis = shortDurationMillis, easing = LinearOutSlowInEasing)) +
            slideInHorizontally(tween(durationMillis, delayMillis = shortDurationMillis, easing = LinearOutSlowInEasing)) { (direction * it * distance).toInt() }) togetherWith
            (fadeOut(tween(shortDurationMillis, easing = FastOutLinearInEasing)) +
                slideOutHorizontally(tween(durationMillis)) { (-direction * it * distance).toInt() })
    }
}

@Composable
internal fun navigationMotion() = NavigationMotion(
    integerResource(R.integer.navigation_motion_duration),
    integerResource(R.integer.navigation_motion_short_duration),
    abs(LocalContext.current.resources.getFraction(R.fraction.navigation_slide_distance, 1, 1)),
)
