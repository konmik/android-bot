package com.zoffl.android.bot.service.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenProtocolReply
import com.zoffl.android.bot.gateway.device.HiddenProtocolRequest
import com.zoffl.android.bot.gateway.device.ScreenUnlock
import com.zoffl.android.bot.gateway.device.UnlockPhase
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.device.HiddenAppOwners
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.CancellationException

class HiddenAppUnlockHandler(
    private val owners: HiddenAppOwners,
    private val screenUnlock: ScreenUnlock,
) {
    suspend fun handle(request: HiddenProtocolRequest.UnlockScreen): HiddenProtocolReply {
        val secret = request.secret
        return try {
            val kind = request.kind
            if (!isAuthorizedRequest(request.owner, kind, secret)) {
                unlockFailure(request.id, UnlockPhase.Initialization)
            } else {
                performScreenUnlock(request.id, kind!!, secret!!)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unlockFailure(request.id, UnlockPhase.Initialization)
        } catch (_: LinkageError) {
            unlockFailure(request.id, UnlockPhase.Initialization)
        } finally {
            secret?.fill('\u0000')
        }
    }

    private fun isAuthorizedRequest(owner: String, kind: CredentialKind?, secret: CharArray?): Boolean =
        owners.allowsPhysical(owner) &&
            kind != null &&
            secret != null &&
            isValidCredentialSecret(kind, secret)

    private suspend fun performScreenUnlock(id: String, kind: CredentialKind, secret: CharArray): HiddenProtocolReply =
        when (val result = screenUnlock.unlock(kind, secret)) {
            is Result.Success -> HiddenProtocolReply.Unlocked(id)
            is Result.Failure -> unlockFailure(id, result.error)
        }

    private fun isValidCredentialSecret(kind: CredentialKind, secret: CharArray): Boolean =
        if (kind == CredentialKind.None) secret.isEmpty() else isValidSecuredCredential(kind, secret)

    private fun isValidSecuredCredential(kind: CredentialKind, secret: CharArray): Boolean =
        if (kind == CredentialKind.Password) isValidPassword(secret) else isValidPin(secret)

    private fun isValidPassword(secret: CharArray): Boolean =
        isValidCredentialLength(secret) && hasNoControlChars(secret)

    private fun hasNoControlChars(secret: CharArray): Boolean =
        secret.all { !it.isISOControl() }

    private fun isValidPin(secret: CharArray): Boolean =
        isValidCredentialLength(secret) && secret.all { it in '0'..'9' }

    private fun isValidCredentialLength(secret: CharArray): Boolean = secret.size in 4..64

    private fun unlockFailure(id: String, phase: UnlockPhase): HiddenProtocolReply.Failure =
        HiddenProtocolReply.Failure(
            id = id,
            error = DeviceError(
                code = "screen_unlock_failed",
                message = "Screen unlock was not confirmed. Replace the screen credential in Settings.",
            ),
            stage = phase.wireName,
        )
}
