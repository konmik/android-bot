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

enum class InputSubmitResult {
    Performed,
    Stale,
}

class HiddenInputProviderGateway(private val dispatchers: AppDispatchers) {
    suspend fun prepareRecovery(appPackage: String, previousInputMethod: String, enabledInputMethods: String): Result<Unit, DeviceError> =
        callInputProvider(appPackage, "prepare", Bundle().apply {
            putString("previous", previousInputMethod)
            putString("enabled", enabledInputMethods)
        }).map {}

    suspend fun clearRecovery(appPackage: String): Result<Unit, DeviceError> =
        callInputProvider(appPackage, "clear", Bundle()).map {}

    suspend fun readRecovery(appPackage: String): Result<InputRecoveryData?, DeviceError> =
        callInputProvider(appPackage, "recovery", Bundle()).map { bundle -> bundle?.let(::decodeRecovery) }

    suspend fun readInputSessionGeneration(appPackage: String): Result<Long?, DeviceError> =
        callInputProvider(appPackage, "generation", Bundle()).map { bundle ->
            if (bundle != null && bundle.containsKey("generation")) bundle.getLong("generation") else null
        }

    suspend fun querySession(
        appPackage: String,
        displayId: Int,
        focusedPackage: String,
        inputOwner: String,
        inputLease: String,
        afterSession: Long?,
    ): Result<Long?, DeviceError> = callInputProvider(
        appPackage,
        "input",
        buildInputExtras(displayId, focusedPackage, inputOwner, inputLease, afterSession, "session"),
    ).map { bundle -> if (bundle != null && bundle.containsKey("session")) bundle.getLong("session", -1L) else null }

    suspend fun typeText(
        appPackage: String,
        displayId: Int,
        focusedPackage: String,
        inputOwner: String,
        inputLease: String,
        afterSession: Long?,
        sessionId: Long,
        text: String,
    ): Result<InputSubmitResult, DeviceError> = mapSubmitResult(
        callInputProvider(
            appPackage,
            "input",
            buildInputExtras(displayId, focusedPackage, inputOwner, inputLease, afterSession, "type").apply {
                putLong("session", sessionId)
                putString("value", text)
            },
        ),
    )

    suspend fun performEditorAction(
        appPackage: String,
        displayId: Int,
        focusedPackage: String,
        inputOwner: String,
        inputLease: String,
        afterSession: Long?,
        sessionId: Long,
    ): Result<InputSubmitResult, DeviceError> = mapSubmitResult(
        callInputProvider(
            appPackage,
            "input",
            buildInputExtras(displayId, focusedPackage, inputOwner, inputLease, afterSession, "editor-action").apply {
                putLong("session", sessionId)
            },
        ),
    )

    private suspend fun callInputProvider(appPackage: String, method: String, extras: Bundle): Result<Bundle?, DeviceError> =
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

    private fun decodeRecovery(bundle: Bundle): InputRecoveryData = InputRecoveryData(
        previousInputMethod = bundle.getString("previous", "").orEmpty(),
        enabledInputMethods = bundle.getString("enabled", "").orEmpty(),
    )

    private fun buildInputExtras(
        displayId: Int,
        focusedPackage: String,
        inputOwner: String,
        inputLease: String,
        afterSession: Long?,
        operation: String,
    ): Bundle = Bundle().apply {
        putInt("displayId", displayId)
        putString("package", focusedPackage)
        putString("inputOwner", inputOwner)
        putString("inputLease", inputLease)
        putLong("afterSession", afterSession ?: -1L)
        putString("operation", operation)
    }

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
