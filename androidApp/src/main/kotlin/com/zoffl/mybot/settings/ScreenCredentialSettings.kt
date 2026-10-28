package com.zoffl.mybot.settings

import kotlinx.coroutines.flow.StateFlow

enum class CredentialKind { Pin, Password, None }

sealed interface CredentialStatus {
    data object Loading : CredentialStatus
    data object Missing : CredentialStatus
    data class Stored(val kind: CredentialKind) : CredentialStatus
    data class NeedsAttention(val kind: CredentialKind? = null) : CredentialStatus
}

class ScreenCredentialDraft(val kind: CredentialKind, value: CharArray) : AutoCloseable {
    private val characters = value.copyOf()
    internal fun copyCharacters(): CharArray = characters.copyOf()
    override fun close() { characters.fill('\u0000') }
    override fun toString(): String = "ScreenCredentialDraft(redacted)"
}

interface ScreenCredentialSettings {
    val status: StateFlow<CredentialStatus>
    suspend fun save(draft: ScreenCredentialDraft)
    suspend fun remove()
}
