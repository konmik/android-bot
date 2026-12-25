package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.readiness.Readiness

data class ScreenCredentialState(val kind: CredentialKind)

data class CredentialAttention(val kind: CredentialKind? = null)

typealias CredentialStatus = Readiness<ScreenCredentialState, CredentialAttention>
