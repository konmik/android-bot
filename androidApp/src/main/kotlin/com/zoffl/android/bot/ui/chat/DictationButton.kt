package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zoffl.android.bot.R
import com.zoffl.android.bot.stateful.speech.DictationState
import com.zoffl.android.bot.ui.components.AppIconButton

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
    val dictationStateDescription = when (state) {
        is DictationState.Idle -> stringResource(R.string.dictation_ready)
        is DictationState.Listening -> stringResource(R.string.dictation_listening)
        is DictationState.Finishing -> stringResource(R.string.dictation_finishing)
    }
    AppIconButton(
        onClick = onToggle,
        enabled = enabled && state !is DictationState.Finishing,
        modifier = Modifier.size(36.dp).semantics {
            stateDescription = dictationStateDescription
        },
    ) {
        Icon(
            painterResource(R.drawable.ic_mic),
            contentDescription = stringResource(R.string.dictation_action),
            tint = if (state is DictationState.Listening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}
