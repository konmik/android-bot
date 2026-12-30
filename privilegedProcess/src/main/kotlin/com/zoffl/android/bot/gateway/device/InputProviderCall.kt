package com.zoffl.android.bot.gateway.device

import android.os.Bundle
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.map
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class InputRecoveryData(
    val previousInputMethod: String,
    val enabledInputMethods: String,
)

data class InputSessionPoll(
    val sessionId: Long?,
)

enum class InputSubmitResult {
    Performed,
    Stale,
}

class HiddenInputProviderGateway(private val dispatchers: AppDispatchers) {
    suspend fun prepareRecovery(
        appPackage: String,
        previousInputMethod: String,
        enabledInputMethods: String,
    ): Result<Unit, DeviceError> =
        callInput(appPackage, "prepare", buildRecoveryBundle(previousInputMethod, enabledInputMethods)).map {}

    suspend fun clearRecovery(appPackage: String): Result<Unit, DeviceError> =
        callInput(appPackage, "clear", Bundle()).map {}

    suspend fun readRecovery(appPackage: String): Result<InputRecoveryData?, DeviceError> =
        callInput(appPackage, "recovery", Bundle()).map { bundle -> bundle?.let(::decodeRecovery) }

    suspend fun readInputSessionGeneration(appPackage: String): Result<Long, DeviceError> =
        callInput(appPackage, "generation", Bundle()).map { bundle -> bundle?.getLong("generation", -1L) ?: -1L }

    suspend fun pollSession(
        appPackage: String,
        displayId: Int,
        focusedPackage: String,
        inputOwner: String,
        inputLease: String,
        afterSession: Long,
    ): Result<InputSessionPoll, DeviceError> {
        val extras = buildInputBaseBundle(displayId, focusedPackage, inputOwner, inputLease, afterSession)
        extras.putString("operation", "session")
        return callInput(appPackage, "input", extras).map(::decodeSessionPoll)
    }

    suspend fun typeText(
        appPackage: String,
        displayId: Int,
        focusedPackage: String,
        inputOwner: String,
        inputLease: String,
        afterSession: Long,
        sessionId: Long,
        text: String,
    ): Result<InputSubmitResult, DeviceError> {
        val extras = buildInputBaseBundle(displayId, focusedPackage, inputOwner, inputLease, afterSession).apply {
            putLong("session", sessionId)
            putString("operation", "type")
            putString("value", text)
        }
        return mapSubmitResult(callInput(appPackage, "input", extras))
    }

    suspend fun performEditorAction(
        appPackage: String,
        displayId: Int,
        focusedPackage: String,
        inputOwner: String,
        inputLease: String,
        afterSession: Long,
        sessionId: Long,
    ): Result<InputSubmitResult, DeviceError> {
        val extras = buildInputBaseBundle(displayId, focusedPackage, inputOwner, inputLease, afterSession).apply {
            putLong("session", sessionId)
            putString("operation", "editor-action")
        }
        return mapSubmitResult(callInput(appPackage, "input", extras))
    }

    private suspend fun callInput(appPackage: String, method: String, extras: Bundle): Result<Bundle?, DeviceError> =
        withContext(dispatchers.io) {
            currentCoroutineContext().ensureActive()
            openExternalContentProvider(
                authority = "$appPackage.adb-input",
                tag = "com.zoffl.android.bot.input",
                unavailableMessage = "Input provider is unavailable.",
            ).flatMap { handle ->
                handle.use { it.call(method, null, extras) }
            }
        }

    private fun buildRecoveryBundle(previousInputMethod: String, enabledInputMethods: String): Bundle = Bundle().apply {
        putString("previous", previousInputMethod)
        putString("enabled", enabledInputMethods)
    }

    private fun decodeRecovery(bundle: Bundle): InputRecoveryData = InputRecoveryData(
        previousInputMethod = bundle.getString("previous", "").orEmpty(),
        enabledInputMethods = bundle.getString("enabled", "").orEmpty(),
    )

    private fun buildInputBaseBundle(
        displayId: Int,
        focusedPackage: String,
        inputOwner: String,
        inputLease: String,
        afterSession: Long,
    ): Bundle = Bundle().apply {
        putInt("displayId", displayId)
        putString("package", focusedPackage)
        putString("inputOwner", inputOwner)
        putString("inputLease", inputLease)
        putLong("afterSession", afterSession)
    }

    private fun decodeSessionPoll(bundle: Bundle?): InputSessionPoll =
        InputSessionPoll(sessionId = if (bundle != null && bundle.containsKey("session")) bundle.getLong("session", -1L) else null)

    private fun mapSubmitResult(result: Result<Bundle?, DeviceError>): Result<InputSubmitResult, DeviceError> = when (result) {
        is Result.Success -> mapSuccessSubmit(result.value)
        is Result.Failure -> mapFailedSubmit(result)
    }

    private fun mapSuccessSubmit(bundle: Bundle?): Result<InputSubmitResult, DeviceError> =
        if (bundle != null) Result.Success(InputSubmitResult.Performed)
        else Result.Failure(DeviceError("action_failed", "action_failed"))

    private fun mapFailedSubmit(failure: Result.Failure<DeviceError>): Result<InputSubmitResult, DeviceError> =
        if (failure.error.code == "stale_input") Result.Success(InputSubmitResult.Stale) else failure
}
