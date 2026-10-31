package com.zoffl.mybot.ui

import com.zoffl.mybot.settings.CredentialStatus

data class SetupReadiness(val model: Boolean, val adb: Boolean, val credential: Boolean, val search: Boolean) {
    val ready: Boolean get() = model && adb && credential && search
}

fun setupReadiness(model: Boolean, adb: Boolean, credential: CredentialStatus, search: Boolean): SetupReadiness =
    SetupReadiness(model, adb, credential is CredentialStatus.Stored, search)
