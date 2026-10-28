package com.zoffl.mybot.ui.chat

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zoffl.mybot.R
import org.koin.compose.getKoin
import org.koin.core.parameter.parametersOf

@Composable
fun DictationButton(
    sessionId: String?,
    enabled: Boolean,
    onTranscript: (String) -> Unit,
    onBusy: (Boolean) -> Unit,
    onError: (String) -> Unit,
) = key(sessionId) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val receiveTranscript by rememberUpdatedState(onTranscript)
    val reportBusy by rememberUpdatedState(onBusy)
    val reportError by rememberUpdatedState(onError)
    val koin = getKoin()
    val session = remember(context, koin) {
        koin.get<DictationSession> {
            parametersOf(DictationCallbacks(context, { receiveTranscript(it) }, { reportBusy(it) }, { reportError(it) }))
        }
    }
    var permissionRequest by remember { mutableStateOf<Any?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionRequest?.let { session.permissionResult(it, granted) }
        permissionRequest = null
    }
    SideEffect { session.setEnabled(enabled) }
    DisposableEffect(session, lifecycle) {
        session.setResumed(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> session.setResumed(true)
                Lifecycle.Event.ON_PAUSE -> session.setResumed(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            session.cancel()
        }
    }
    val state = session.state
    IconButton(
        onClick = {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            session.toggle(granted)?.let { request ->
                permissionRequest = request
                permission.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        enabled = enabled && (state == DictationState.Idle || state is DictationState.Listening),
        modifier = Modifier.size(36.dp).semantics {
            stateDescription = when (state) {
                DictationState.Idle -> "Ready"
                is DictationState.AwaitingPermission -> "Waiting for microphone permission"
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
