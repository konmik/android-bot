package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.stateful.readiness.Readiness
import java.io.Closeable


enum class CredentialKind { Pin, Password, None }

data class ScreenCredentialState(val kind: CredentialKind)

data class CredentialAttention(val kind: CredentialKind? = null)

typealias CredentialStatus = Readiness<ScreenCredentialState, CredentialAttention>

class ScreenCredentialDraft(val kind: CredentialKind, value: CharArray) : Closeable {
    private val characters = value.copyOf()
    fun copyCharacters(): CharArray = characters.copyOf()
    override fun close() { characters.fill('\u0000') }
    override fun toString(): String = "ScreenCredentialDraft(redacted)"
}
