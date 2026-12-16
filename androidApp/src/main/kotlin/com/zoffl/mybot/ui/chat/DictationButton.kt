package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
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
import com.zoffl.mybot.stateful.speech.DictationState
import com.zoffl.mybot.ui.components.AppIconButton

@Composable
fun DictationButton(
    state: DictationState,
    enabled: Boolean,
    onToggle: () -> Unit,
    onCancel: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(onCancel, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) onCancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            onCancel()
        }
    }
    AppIconButton(
        onClick = onToggle,
        enabled = enabled && state !is DictationState.Finishing,
        modifier = Modifier.size(36.dp).semantics {
            stateDescription = when (state) {
                is DictationState.Idle -> "Ready"
                is DictationState.Listening -> "Listening"
                is DictationState.Finishing -> "Finishing dictation"
            }
        },
    ) {
        Icon(
            painterResource(R.drawable.ic_mic),
            contentDescription = "Dictate",
            tint = if (state is DictationState.Listening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}
