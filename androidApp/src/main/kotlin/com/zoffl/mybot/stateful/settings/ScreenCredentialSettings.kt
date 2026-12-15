package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.stateful.readiness.Readiness

data class ScreenCredentialState(val kind: CredentialKind)

data class CredentialAttention(val kind: CredentialKind? = null)

typealias CredentialStatus = Readiness<ScreenCredentialState, CredentialAttention>
