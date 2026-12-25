package com.zoffl.android.bot.service.device

import android.content.Context
import com.zoffl.android.bot.gateway.device.AndroidKeyguard
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.ScreenUnlock
import com.zoffl.android.bot.gateway.device.UnlockPhase
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import org.json.JSONObject

suspend fun handleHiddenScreenUnlock(
    request: JSONObject,
    owners: Map<String, DisplayPolicy>,
    context: Context,
    shell: HiddenShell,
    ioDispatcher: CoroutineDispatcher,
): JSONObject {
    val parsed = parseUnlockRequest(request, owners) ?: return unlockFailure(UnlockPhase.Initialization)
    return executeUnlock(parsed.first, parsed.second, context, shell, ioDispatcher)
}

private fun credentialValidators(): Map<CredentialKind, (CharArray) -> Boolean> = mapOf(
    CredentialKind.None to ::isEmptySecret,
    CredentialKind.Password to ::isValidPassword,
    CredentialKind.Pin to ::isValidPin,
)

private fun parseUnlockRequest(
    request: JSONObject,
    owners: Map<String, DisplayPolicy>,
): Pair<CredentialKind, CharArray>? {
    if (owners[request.optString("owner")] != DisplayPolicy.PhysicalAllowed) return null
    val arguments = request.remove("args") as? JSONObject ?: return null
    return parseUnlockArguments(arguments)
}

private fun parseUnlockArguments(arguments: JSONObject): Pair<CredentialKind, CharArray>? {
    val kind = findCredentialKind(arguments.opt("kind")) ?: return null
    val rawSecret = arguments.remove("secret") as? String ?: return null
    return kind to rawSecret.toCharArray()
}

private fun findCredentialKind(rawKind: Any?): CredentialKind? {
    for (entry in CredentialKind.entries) {
        if (entry.name == rawKind) return entry
    }
    return null
}

private suspend fun executeUnlock(
    kind: CredentialKind,
    secret: CharArray,
    context: Context,
    shell: HiddenShell,
    ioDispatcher: CoroutineDispatcher,
): JSONObject {
    try {
        if (!isValidCredentialSecret(kind, secret)) return unlockFailure(UnlockPhase.Initialization)
        return performScreenUnlock(kind, secret, context, shell, ioDispatcher)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return unlockFailure(UnlockPhase.Initialization)
    } catch (_: LinkageError) {
        return unlockFailure(UnlockPhase.Initialization)
    } finally {
        secret.fill('\u0000')
    }
}

private suspend fun performScreenUnlock(
    kind: CredentialKind,
    secret: CharArray,
    context: Context,
    shell: HiddenShell,
    ioDispatcher: CoroutineDispatcher,
): JSONObject {
    val unlock = ScreenUnlock(AndroidKeyguard(context, shell, ioDispatcher), ioDispatcher)
    return when (val result = unlock.unlock(kind, secret)) {
        is Result.Success -> JSONObject().put("ok", true).put("result", JSONObject().put("unlocked", true))
        is Result.Failure -> unlockFailure(result.error)
    }
}

private fun isValidCredentialSecret(kind: CredentialKind, secret: CharArray): Boolean {
    val validator = credentialValidators()[kind] ?: return false
    return validator(secret)
}

private fun isEmptySecret(secret: CharArray): Boolean = secret.isEmpty()

private fun isValidPassword(secret: CharArray): Boolean =
    if (isValidCredentialLength(secret)) hasNoControlChars(secret) else false

private fun hasNoControlChars(secret: CharArray): Boolean =
    scanValidPasswordChars(secret) == secret.size

private fun scanValidPasswordChars(secret: CharArray): Int {
    var index = 0
    while (isValidPasswordCharAt(secret, index)) {
        index++
    }
    return index
}

private fun isValidPasswordCharAt(secret: CharArray, index: Int): Boolean =
    if (index < secret.size) isNonControlChar(secret[index]) else false

private fun isNonControlChar(ch: Char): Boolean = !ch.isISOControl()

private fun isValidPin(secret: CharArray): Boolean {
    if (!isValidCredentialLength(secret)) return false
    for (ch in secret) {
        if (!isAsciiDigit(ch)) return false
    }
    return true
}

private fun isValidCredentialLength(secret: CharArray): Boolean = secret.size in 4..64

private fun isAsciiDigit(ch: Char): Boolean = ch in '0'..'9'

private fun unlockFailure(phase: UnlockPhase): JSONObject = JSONObject().put("ok", false).put(
    "error",
    JSONObject()
        .put("code", "screen_unlock_failed")
        .put("stage", phase.wireName)
        .put("message", "Screen unlock was not confirmed. Replace the screen credential in Settings."),
)
