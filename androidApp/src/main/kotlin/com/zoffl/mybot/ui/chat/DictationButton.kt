package com.zoffl.mybot.ui.chat

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zoffl.mybot.R

data class DictationUiState(
    val phase: DictationPhase = DictationPhase.Idle,
    val requestPermission: Boolean = false,
)

@Composable
fun DictationButton(
    state: DictationUiState,
    enabled: Boolean,
    onToggle: () -> Unit,
    onPermissionResult: (Boolean) -> Unit,
    onConsumePermissionRequest: () -> Unit,
    onResumed: (Boolean) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        onPermissionResult(granted)
    }
    DisposableEffect(onResumed, lifecycle) {
        onResumed(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> onResumed(true)
                Lifecycle.Event.ON_PAUSE -> onResumed(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            onResumed(false)
        }
    }
    LaunchedEffect(state.requestPermission) {
        if (state.requestPermission) {
            onConsumePermissionRequest()
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val phase = state.phase
    IconButton(
        onClick = onToggle,
        enabled = enabled && (phase == DictationPhase.Idle || phase == DictationPhase.Listening),
        modifier = Modifier.size(36.dp).semantics {
            stateDescription = when (phase) {
                DictationPhase.Idle -> "Ready"
                DictationPhase.AwaitingPermission -> "Waiting for microphone permission"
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

fun TextFieldValue.insertDictation(transcript: String): TextFieldValue {
    val before = text.substring(0, selection.min)
    val after = text.substring(selection.max)
    fun needsSpace(left: Char?, right: Char?): Boolean = left != null && right != null &&
        !left.isWhitespace() && !right.isWhitespace() && left !in "([{" && right !in ".,!?;:)]}"
    val leading = if (needsSpace(before.lastOrNull(), transcript.firstOrNull())) " " else ""
    val trailing = if (needsSpace(transcript.lastOrNull(), after.firstOrNull())) " " else ""
    return TextFieldValue(
        text = before + leading + transcript + trailing + after,
        selection = TextRange(before.length + leading.length + transcript.length),
    )
}
