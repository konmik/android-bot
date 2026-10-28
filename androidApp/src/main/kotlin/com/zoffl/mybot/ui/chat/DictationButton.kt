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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zoffl.mybot.R
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import android.content.Context
import org.koin.core.parameter.parametersOf

@Composable
internal fun DictationButton(
    sessionId: String?,
    enabled: Boolean,
    onTranscript: (String) -> Unit,
    onBusy: (Boolean) -> Unit,
    onError: (String) -> Unit,
) = key(sessionId) {
    DictationControl(sessionId, enabled, onTranscript, onBusy, onError)
}

@Composable
private fun DictationControl(
    sessionId: String?,
    enabled: Boolean,
    onTranscript: (String) -> Unit,
    onBusy: (Boolean) -> Unit,
    onError: (String) -> Unit,
    context: Context = LocalContext.current.applicationContext,
    session: DictationSession = koinInject(parameters = {
        parametersOf(DictationCallbacks(context, onTranscript, onBusy, onError))
    }),
    model: DictationViewModel = viewModel(key = "dictation-$sessionId") { DictationViewModel(context, session) },
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var permissionRequest by remember { mutableStateOf<Any?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionRequest?.let { model.permissionResult(it, granted) }
        permissionRequest = null
    }
    SideEffect { model.setEnabled(enabled) }
    DisposableEffect(model, lifecycle) {
        model.setResumed(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> model.setResumed(true)
                Lifecycle.Event.ON_PAUSE -> model.setResumed(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            model.cancel()
        }
    }
    val ui by model.state.collectAsState()
    val state = ui.phase
    IconButton(
        onClick = {
            model.toggle()?.let { request ->
                permissionRequest = request
                permission.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        enabled = enabled && (state == DictationPhase.Idle || state == DictationPhase.Listening),
        modifier = Modifier.size(36.dp).semantics {
            stateDescription = when (state) {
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
            tint = if (state == DictationPhase.Listening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

internal fun TextFieldValue.insertDictation(transcript: String): TextFieldValue {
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
