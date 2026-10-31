package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.readiness.Readiness

import kotlinx.coroutines.flow.StateFlow

enum class CredentialKind { Pin, Password, None }

sealed interface CredentialStatus {
    val readiness: Readiness<CredentialKind>
        get() = when (this) {
            Loading -> Readiness.Loading
            is Stored -> Readiness.Ready(kind)
            Missing, is NeedsAttention -> Readiness.NotSetUp
        }

    data object Loading : CredentialStatus
    data object Missing : CredentialStatus
    data class Stored(val kind: CredentialKind) : CredentialStatus
    data class NeedsAttention(val kind: CredentialKind? = null) : CredentialStatus
}

class ScreenCredentialDraft(val kind: CredentialKind, value: CharArray) : AutoCloseable {
    private val characters = value.copyOf()
    fun copyCharacters(): CharArray = characters.copyOf()
    override fun close() { characters.fill('\u0000') }
    override fun toString(): String = "ScreenCredentialDraft(redacted)"
}

interface ScreenCredentialSettings {
    val status: StateFlow<CredentialStatus>
    suspend fun save(draft: ScreenCredentialDraft): Result<Unit, String>
    suspend fun remove(): Result<Unit, String>
}
