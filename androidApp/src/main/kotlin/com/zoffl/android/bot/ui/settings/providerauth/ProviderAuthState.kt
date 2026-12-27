package com.zoffl.android.bot.ui.settings.providerauth

import androidx.lifecycle.SavedStateHandle
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.stateful.settings.ActiveAuthPrompt
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.util.UiText
import java.util.UUID

sealed interface ProviderAuthCopyFeedback {
    data class Copied(val message: UiText) : ProviderAuthCopyFeedback
    data class Failed(val error: UiText) : ProviderAuthCopyFeedback
}

data class ProviderAuthUrlState(
    val url: String,
    val copyFeedback: ProviderAuthCopyFeedback? = null,
    val browserError: UiText? = null,
)

data class ProviderAuthPromptState(
    val id: String,
    val prompt: AuthPrompt,
    val submitting: Boolean = false,
    val error: UiText? = null,
)

sealed interface ProviderAuthStage {
    data object Starting : ProviderAuthStage

    data class Active(
        val message: UiText? = null,
        val userCode: String? = null,
        val urlAction: ProviderAuthUrlState? = null,
        val prompt: ProviderAuthPromptState? = null,
    ) : ProviderAuthStage

    data class Failed(val error: UiText) : ProviderAuthStage
    data object Cancelling : ProviderAuthStage
    data object Removing : ProviderAuthStage
    data object Cancelled : ProviderAuthStage
    data object Finished : ProviderAuthStage
}

data class ProviderAuthUiState(
    val providerName: String?,
    val stage: ProviderAuthStage,
    val canRemove: Boolean = false,
)

data class CopyKey(val url: String, val userCode: String?)

data class ScopedBrowserError(val url: String, val error: UiText)

data class ScopedCopyFeedback(val key: CopyKey, val feedback: ProviderAuthCopyFeedback)

sealed interface AuthLifecyclePhase {
    data class Running(
        val token: String,
        val signInStarted: Boolean = false,
        val browserError: ScopedBrowserError? = null,
        val copyFeedback: ScopedCopyFeedback? = null,
    ) : AuthLifecyclePhase
    data class Failed(val error: UiText, val needsDiscard: Boolean) : AuthLifecyclePhase
    data object Cancelling : AuthLifecyclePhase
    data object Removing : AuthLifecyclePhase
    data object Cancelled : AuthLifecyclePhase
    data object Finished : AuthLifecyclePhase
}

data class ProviderAuthInternals(
    val providerState: ProviderState,
    val authState: ProviderAuthState,
    val phase: AuthLifecyclePhase,
)

private fun resolveProviderName(providerId: String, source: ProviderState): String? {
    val catalog = source.catalog() ?: return null
    return catalog.providers.firstOrNull { it.id == providerId }?.name ?: providerId
}

fun ownedActiveAuth(token: String, auth: ProviderAuthState): ProviderAuthState.Active? =
    if (auth is ProviderAuthState.Active && auth.sessionToken == token) auth else null

private fun hasAuthContent(auth: ProviderAuthState.Active): Boolean =
    auth.message != null || auth.url != null || auth.userCode != null || auth.activePrompt != null

private fun projectUrlState(
    auth: ProviderAuthState.Active,
    running: AuthLifecyclePhase.Running,
): ProviderAuthUrlState? {
    val url = auth.url ?: return null
    return ProviderAuthUrlState(
        url = url,
        copyFeedback = matchingCopyFeedback(running.copyFeedback, url, auth.userCode),
        browserError = matchingBrowserError(running.browserError, url),
    )
}

private fun matchingCopyFeedback(
    scoped: ScopedCopyFeedback?,
    url: String,
    userCode: String?,
): ProviderAuthCopyFeedback? {
    if (scoped == null || scoped.key.url != url) return null
    return scoped.feedback.takeIf { matchesCopyUserCode(scoped.key.userCode, userCode) }
}

private fun matchesCopyUserCode(scopedCode: String?, currentCode: String?): Boolean =
    scopedCode == null || scopedCode == currentCode

private fun matchingBrowserError(scoped: ScopedBrowserError?, url: String): UiText? =
    if (scoped != null && scoped.url == url) scoped.error else null

private fun projectPromptState(activePrompt: ActiveAuthPrompt): ProviderAuthPromptState = ProviderAuthPromptState(
    id = activePrompt.id,
    prompt = activePrompt.prompt,
    submitting = activePrompt.submitting,
    error = activePrompt.error?.let(UiText::Literal),
)

private fun projectAuthStage(
    auth: ProviderAuthState,
    phase: AuthLifecyclePhase,
): ProviderAuthStage = when (phase) {
    AuthLifecyclePhase.Cancelled -> ProviderAuthStage.Cancelled
    AuthLifecyclePhase.Cancelling -> ProviderAuthStage.Cancelling
    AuthLifecyclePhase.Removing -> ProviderAuthStage.Removing
    AuthLifecyclePhase.Finished -> ProviderAuthStage.Finished
    is AuthLifecyclePhase.Failed -> ProviderAuthStage.Failed(phase.error)
    is AuthLifecyclePhase.Running -> projectRunningAuthStage(auth, phase)
}

private fun projectRunningAuthStage(auth: ProviderAuthState, phase: AuthLifecyclePhase.Running): ProviderAuthStage {
    val activeAuth = ownedActiveAuth(phase.token, auth)
    if (activeAuth == null || !hasAuthContent(activeAuth)) return ProviderAuthStage.Starting
    return ProviderAuthStage.Active(
        message = activeAuth.message,
        userCode = activeAuth.userCode,
        urlAction = projectUrlState(activeAuth, phase),
        prompt = activeAuth.activePrompt?.let(::projectPromptState),
    )
}

private fun isProviderRemovable(providerId: String, draftId: String?, source: ProviderState): Boolean {
    if (draftId != null) return false
    val provider = source.catalog()?.providers?.firstOrNull { it.id == providerId } ?: return false
    return provider.removable
}

fun projectProviderAuthUiState(
    providerId: String,
    draftId: String?,
    internals: ProviderAuthInternals,
): ProviderAuthUiState =
    ProviderAuthUiState(
        providerName = resolveProviderName(providerId, internals.providerState),
        stage = projectAuthStage(internals.authState, internals.phase),
        canRemove = isProviderRemovable(providerId, draftId, internals.providerState),
    )

fun initialAuthPhase(savedState: SavedStateHandle): AuthLifecyclePhase = when {
    savedState.get<Boolean>("cancelled") == true -> AuthLifecyclePhase.Cancelled
    savedState.get<Boolean>("finished") == true -> AuthLifecyclePhase.Finished
    savedState.get<Boolean>("started") == true -> AuthLifecyclePhase.Failed(
        error = UiText.Resource(R.string.provider_auth_interrupted),
        needsDiscard = false,
    )
    else -> AuthLifecyclePhase.Running(token = UUID.randomUUID().toString())
}
