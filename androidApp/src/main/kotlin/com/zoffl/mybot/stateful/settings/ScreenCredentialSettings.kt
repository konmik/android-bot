package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.readiness.Readiness

import kotlinx.coroutines.flow.StateFlow

enum class CredentialKind { Pin, Password, None }

data class ScreenCredentialState(val kind: CredentialKind)

data class CredentialAttention(val kind: CredentialKind? = null)

typealias CredentialStatus = Readiness<ScreenCredentialState, CredentialAttention>

class ScreenCredentialDraft(val kind: CredentialKind, value: CharArray) : AutoCloseable {
    private val characters = value.copyOf()
    fun copyCharacters(): CharArray = characters.copyOf()
    override fun close() { characters.fill('\u0000') }
    override fun toString(): String = "ScreenCredentialDraft(redacted)"
}

interface ScreenCredentialSettings {
    val state: StateFlow<CredentialStatus>
    suspend fun save(draft: ScreenCredentialDraft): Result<Unit, String>
    suspend fun remove(): Result<Unit, String>
}
