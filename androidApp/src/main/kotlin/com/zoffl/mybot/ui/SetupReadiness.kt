package com.zoffl.mybot.ui

import com.zoffl.mybot.settings.CredentialStatus

data class SetupReadiness(val model: Boolean, val adb: Boolean, val credential: Boolean) {
    val ready: Boolean get() = model && adb && credential
}

fun setupReadiness(model: Boolean, adb: Boolean, credential: CredentialStatus): SetupReadiness =
    SetupReadiness(model, adb, credential is CredentialStatus.Stored)
