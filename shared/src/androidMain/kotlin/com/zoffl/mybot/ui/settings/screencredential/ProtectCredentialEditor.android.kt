package com.zoffl.mybot.ui.settings.screencredential

import android.app.Activity
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal actual fun ProtectCredentialEditor(onStop: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val clear = rememberUpdatedState(onStop)
    DisposableEffect(context, lifecycle) {
        var current = context
        while (current is ContextWrapper && current !is Activity) current = current.baseContext
        val window = (current as? Activity)?.window
        val protected = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) != 0
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) clear.value() }
        lifecycle.addObserver(observer)
        onDispose {
            clear.value()
            lifecycle.removeObserver(observer)
            if (!protected) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
