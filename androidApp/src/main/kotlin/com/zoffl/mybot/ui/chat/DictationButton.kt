package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zoffl.mybot.R
import com.zoffl.mybot.stateful.speech.DictationPhase

@Composable
fun DictationButton(
    phase: DictationPhase,
    enabled: Boolean,
    onToggle: () -> Unit,
    onScreenResumedChanged: (Boolean) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(onScreenResumedChanged, lifecycle) {
        onScreenResumedChanged(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> onScreenResumedChanged(true)
                Lifecycle.Event.ON_PAUSE -> onScreenResumedChanged(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            onScreenResumedChanged(false)
        }
    }
    IconButton(
        onClick = onToggle,
        enabled = enabled && (phase == DictationPhase.Idle || phase == DictationPhase.Listening),
        modifier = Modifier.size(36.dp).semantics {
            stateDescription = when (phase) {
                DictationPhase.Idle -> "Ready"
                DictationPhase.Listening -> "Listening"
                DictationPhase.Finishing -> "Finishing dictation"
            }
        },
    ) {
        Icon(
            painterResource(R.drawable.ic_mic),
            contentDescription = "Dictate",
            tint = if (phase == DictationPhase.Listening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}
