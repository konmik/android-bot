package com.zoffl.mybot.gateway.speech

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

fun interface MicrophonePermission {
    fun granted(): Boolean
}

class AndroidMicrophonePermission(private val context: Context) : MicrophonePermission {
    override fun granted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
