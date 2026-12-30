package com.zoffl.android.bot.gateway.device

import android.inputmethodservice.InputMethodService
import android.text.TextUtils
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext

sealed interface AdbInputEvent {
    data object Attached : AdbInputEvent
    data object Detached : AdbInputEvent
    data object InputStarted : AdbInputEvent
    data object InputFinished : AdbInputEvent
}

sealed interface AdbInputReply {
    data class Session(val session: Long, val generation: Long) : AdbInputReply
    data class Performed(val generation: Long) : AdbInputReply
    data class Failed(
        val error: String,
        val generation: Long,
        val inputStarted: Boolean? = null,
        val hasConnection: Boolean? = null,
        val inputType: Int? = null,
        val packageName: String? = null,
        val displayId: Int? = null,
    ) : AdbInputReply
}

val AdbInputReply.generation: Long
    get() = when (this) {
        is AdbInputReply.Session -> generation
        is AdbInputReply.Performed -> generation
        is AdbInputReply.Failed -> generation
    }

class AdbInputGateway(private val dispatchers: AppDispatchers) {
    private val lock = Any()
    private var ime: InputMethodService? = null
    private val mutableEvents = MutableSharedFlow<AdbInputEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: Flow<AdbInputEvent> = mutableEvents.asSharedFlow()

    fun onServiceCreated(service: InputMethodService) {
        synchronized(lock) {
            ime = service
        }
        mutableEvents.tryEmit(AdbInputEvent.Attached)
    }

    fun onServiceDestroyed(service: InputMethodService) {
        val detached = synchronized(lock) {
            if (ime === service) {
                ime = null
                true
            } else {
                false
            }
        }
        if (detached) mutableEvents.tryEmit(AdbInputEvent.Detached)
    }

    fun onInputStarted() {
        mutableEvents.tryEmit(AdbInputEvent.InputStarted)
    }

    fun onInputFinished() {
        mutableEvents.tryEmit(AdbInputEvent.InputFinished)
    }

    suspend fun acquireSession(
        generation: Long,
        packageName: String,
        displayId: Int,
        afterSession: Long,
    ): AdbInputReply = runOnIme("input_pending", generation) { service ->
        validateAcquiringEditor(service, packageName, displayId, generation, afterSession)
            ?: AdbInputReply.Session(generation, generation)
    }

    suspend fun typeText(
        generation: Long,
        packageName: String,
        displayId: Int,
        expectedSession: Long,
        value: String,
    ): AdbInputReply = runEditorAction(generation, packageName, displayId, expectedSession) { connection, _ ->
        replaceExtractedText(connection, value, generation)
    }

    suspend fun performEditorAction(
        generation: Long,
        packageName: String,
        displayId: Int,
        expectedSession: Long,
    ): AdbInputReply = runEditorAction(generation, packageName, displayId, expectedSession) { connection, info ->
        val action = if (info.actionId != 0) info.actionId else info.imeOptions and EditorInfo.IME_MASK_ACTION
        if (connection.performEditorAction(action)) AdbInputReply.Performed(generation)
        else AdbInputReply.Failed("action_failed", generation)
    }

    suspend fun recoverKeyboard(previousIme: String): Result<Unit, String> = withContext(dispatchers.mainImmediate) {
        val service = synchronized(lock) { ime } ?: return@withContext Result.Success(Unit)
        if (!canSwitchToPreviousIme(service, previousIme)) return@withContext Result.Success(Unit)
        captureResult("Could not switch input method.") {
            service.switchInputMethod(previousIme)
        }
    }

    private suspend fun runEditorAction(
        generation: Long,
        packageName: String,
        displayId: Int,
        expectedSession: Long,
        action: (InputConnection, EditorInfo) -> AdbInputReply,
    ): AdbInputReply = runOnIme("stale_input", generation) { service ->
        val [info, currentDisplayId] = activeEditor(service)
            ?: return@runOnIme invalidEditor(service, "not_found", generation)
        val connection = resolveEditorConnection(service, info, currentDisplayId, packageName, displayId, "not_found", "not_found")
            .getOrElse { return@runOnIme invalidEditor(service, it, generation) }
        if ((expectedSession < 0) or (expectedSession != generation)) {
            return@runOnIme AdbInputReply.Failed("stale_input", generation)
        }
        action(connection, info)
    }

    private suspend fun runOnIme(
        detachedError: String,
        generation: Long,
        action: (InputMethodService) -> AdbInputReply,
    ): AdbInputReply = withContext(dispatchers.mainImmediate) {
        val service = synchronized(lock) { ime } ?: return@withContext AdbInputReply.Failed(detachedError, generation)
        captureResult({ AdbInputReply.Failed("action_failed", generation) }) {
            action(service)
        }.getOrElse { it }
    }

    private fun canSwitchToPreviousIme(service: InputMethodService, previousIme: String): Boolean =
        (service.display?.displayId == 0) and previousIme.isNotEmpty() and (previousIme != "null")

    private fun replaceExtractedText(connection: InputConnection, value: String, generation: Long): AdbInputReply {
        val before = connection.getExtractedText(ExtractedTextRequest(), 0)
            ?: return AdbInputReply.Failed("stale_input", generation)
        val beforeText = fullExtractedText(before) ?: return AdbInputReply.Failed("action_failed", generation)
        if (!connection.replaceText(0, beforeText.length, value, 1, null)) {
            return AdbInputReply.Failed("action_failed", generation)
        }
        return verifyReplacedText(connection, value, generation)
    }

    private fun verifyReplacedText(connection: InputConnection, value: String, generation: Long): AdbInputReply {
        val after = connection.getExtractedText(ExtractedTextRequest(), 0)
            ?: return AdbInputReply.Failed("stale_input", generation)
        val afterText = fullExtractedText(after)
        return if (afterText != null && TextUtils.equals(value, afterText)) {
            AdbInputReply.Performed(generation)
        } else {
            AdbInputReply.Failed("action_failed", generation)
        }
    }

    private fun fullExtractedText(extracted: ExtractedText): CharSequence? {
        val text = extracted.text ?: return null
        return if ((extracted.startOffset == 0) and (extracted.partialStartOffset < 0)) text else null
    }

    private fun activeEditor(service: InputMethodService): Pair<EditorInfo, Int>? {
        if (!service.currentInputStarted) return null
        val info = service.currentInputEditorInfo ?: return null
        val display = service.display ?: return null
        return info to display.displayId
    }

    private fun validateAcquiringEditor(
        service: InputMethodService,
        packageName: String,
        displayId: Int,
        generation: Long,
        afterSession: Long,
    ): AdbInputReply.Failed? {
        val [info, currentDisplayId] = activeEditor(service)
            ?: return invalidEditor(service, "input_pending", generation)
        if (generation <= afterSession) return invalidEditor(service, "stale_input", generation)
        val connection = resolveEditorConnection(service, info, currentDisplayId, packageName, displayId, "input_pending", "stale_input")
        return if (connection is Result.Failure) invalidEditor(service, connection.error, generation) else null
    }

    private fun resolveEditorConnection(
        service: InputMethodService,
        info: EditorInfo,
        currentDisplayId: Int,
        packageName: String,
        displayId: Int,
        missingError: String,
        mismatchError: String,
    ): Result<InputConnection, String> {
        if ((info.packageName != packageName) or (currentDisplayId != displayId)) return Result.Failure(mismatchError)
        if (info.inputType == 0) return Result.Failure("not_found")
        val connection = service.currentInputConnection ?: return Result.Failure(missingError)
        return Result.Success(connection)
    }

    private fun invalidEditor(service: InputMethodService, error: String, generation: Long): AdbInputReply.Failed {
        val connection = service.currentInputConnection
        val info = service.currentInputEditorInfo
        val currentDisplay = service.display
        return AdbInputReply.Failed(
            error = error,
            generation = generation,
            inputStarted = service.currentInputStarted,
            hasConnection = connection != null,
            inputType = info?.inputType ?: 0,
            packageName = info?.packageName,
            displayId = currentDisplay?.displayId ?: -1,
        )
    }
}
