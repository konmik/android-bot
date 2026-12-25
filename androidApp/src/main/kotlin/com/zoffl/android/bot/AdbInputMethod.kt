package com.zoffl.android.bot

import android.inputmethodservice.InputMethodService
import android.text.TextUtils
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.widget.TextView
import com.zoffl.android.bot.stateful.device.ActiveInputOperation
import com.zoffl.android.bot.stateful.device.AdbInputMethodState
import com.zoffl.android.bot.stateful.device.AdbInputReply
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.PendingKeyboardRecovery
import com.zoffl.android.bot.stateful.device.activeOperationId
import com.zoffl.android.bot.util.AppDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AdbInputMethod(
    private val inputSession: AdbInputSession,
    dispatchers: AppDispatchers,
) : InputMethodService() {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private var handledOperationId = 0L
    private var handledRecoveryId = 0L

    override fun onCreate() {
        super.onCreate()
        inputSession.setAttached(true)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            inputSession.state.collect { handleStateUpdate(it) }
        }
    }

    private fun handleStateUpdate(state: AdbInputMethodState) {
        state.recovery?.let(::handleRecovery)
        state.activeOperation?.let { handleActiveOperation(it, state.generation) }
    }

    private fun handleRecovery(recovery: PendingKeyboardRecovery) {
        if (recovery.id == handledRecoveryId) return
        handledRecoveryId = recovery.id
        if (canSwitchToPreviousIme(recovery.previous)) {
            try { switchInputMethod(recovery.previous) } catch (_: RuntimeException) { }
        }
        inputSession.clearRecovery(recovery.id)
    }

    private fun canSwitchToPreviousIme(previous: String): Boolean =
        isPrimaryDisplay() && previous.isNotEmpty() && previous != "null"

    private fun isPrimaryDisplay(): Boolean = display?.displayId == 0

    private fun handleActiveOperation(operation: ActiveInputOperation, generation: Long) {
        val id = activeOperationId(operation)
        if (id == handledOperationId) return
        handledOperationId = id
        inputSession.completeOperation(id, handleOperation(operation, generation))
    }

    override fun onDestroy() {
        scope.cancel()
        inputSession.setAttached(false)
        super.onDestroy()
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        inputSession.advanceGeneration()
        inputSession.setAttached(true)
    }

    override fun onFinishInput() {
        inputSession.advanceGeneration()
        super.onFinishInput()
    }

    override fun onCreateInputView(): View = TextView(this).apply { minimumHeight = 1 }

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return true
    }

    private fun handleOperation(operation: ActiveInputOperation, generation: Long): AdbInputReply = when (operation) {
        is ActiveInputOperation.SessionLookup -> acquireSession(operation, generation)
        is ActiveInputOperation.TextEntry -> typeText(operation, generation)
        is ActiveInputOperation.EditorAction -> performEditorAction(operation, generation)
    }

    private fun acquireSession(operation: ActiveInputOperation.SessionLookup, generation: Long): AdbInputReply =
        validateEditor(
            packageName = operation.packageName,
            displayId = operation.displayId,
            generation = generation,
            acquiring = true,
            afterSession = operation.afterSession,
        ) ?: AdbInputReply.Session(generation, generation)

    private fun typeText(operation: ActiveInputOperation.TextEntry, generation: Long): AdbInputReply {
        val failure = validateEditor(
            packageName = operation.packageName,
            displayId = operation.displayId,
            generation = generation,
            acquiring = false,
            expectedSession = operation.expectedSession,
        )
        if (failure != null) return failure
        val connection = currentInputConnection ?: return invalidEditor("not_found", generation)
        return replaceExtractedText(connection, operation.value, generation)
    }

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

    private fun fullExtractedText(extracted: ExtractedText): CharSequence? =
        if (extracted.text != null && extracted.startOffset == 0 && extracted.partialStartOffset < 0) extracted.text else null

    private fun performEditorAction(operation: ActiveInputOperation.EditorAction, generation: Long): AdbInputReply {
        val failure = validateEditor(
            packageName = operation.packageName,
            displayId = operation.displayId,
            generation = generation,
            acquiring = false,
            expectedSession = operation.expectedSession,
        )
        if (failure != null) return failure
        return dispatchEditorAction(generation)
    }

    private fun dispatchEditorAction(generation: Long): AdbInputReply {
        val connection = currentInputConnection ?: return invalidEditor("not_found", generation)
        return dispatchEditorActionWithConnection(connection, generation)
    }

    private fun dispatchEditorActionWithConnection(connection: InputConnection, generation: Long): AdbInputReply {
        val info = currentInputEditorInfo ?: return invalidEditor("not_found", generation)
        return executeEditorAction(connection, resolveEditorAction(info), generation)
    }

    private fun resolveEditorAction(info: EditorInfo): Int =
        if (info.actionId != 0) info.actionId else info.imeOptions and EditorInfo.IME_MASK_ACTION

    private fun executeEditorAction(connection: InputConnection, action: Int, generation: Long): AdbInputReply =
        if (connection.performEditorAction(action)) {
            AdbInputReply.Performed(generation)
        } else {
            AdbInputReply.Failed("action_failed", generation)
        }

    private fun validateEditor(
        packageName: String,
        displayId: Int,
        generation: Long,
        acquiring: Boolean,
        afterSession: Long = -1L,
        expectedSession: Long = -1L,
    ): AdbInputReply.Failed? {
        val error = editorValidationError(currentInputConnection, packageName, displayId, generation, acquiring, afterSession)
        if (error != null) return invalidEditor(error, generation)
        return validateExpectedSession(acquiring, expectedSession, generation)
    }

    private fun editorValidationError(
        connection: InputConnection?,
        packageName: String,
        displayId: Int,
        generation: Long,
        acquiring: Boolean,
        afterSession: Long,
    ): String? {
        val info = currentInputEditorInfo
        val currentDisplay = display
        if (!currentInputStarted || info == null || currentDisplay == null) return missingEditorError(acquiring)
        return editorStateError(connection, info, currentDisplay.displayId, packageName, displayId, generation, acquiring, afterSession)
    }

    private fun editorStateError(
        connection: InputConnection?,
        info: EditorInfo,
        currentDisplayId: Int,
        packageName: String,
        displayId: Int,
        generation: Long,
        acquiring: Boolean,
        afterSession: Long,
    ): String? {
        if (acquiring && generation <= afterSession) return "stale_input"
        return editorTargetError(connection, info, currentDisplayId, packageName, displayId, acquiring)
    }

    private fun editorTargetError(
        connection: InputConnection?,
        info: EditorInfo,
        currentDisplayId: Int,
        packageName: String,
        displayId: Int,
        acquiring: Boolean,
    ): String? {
        if (isTargetMismatch(info, currentDisplayId, packageName, displayId)) return mismatchEditorError(acquiring)
        if (info.inputType == 0) return "not_found"
        return if (connection == null) missingEditorError(acquiring) else null
    }

    private fun isTargetMismatch(info: EditorInfo, currentDisplayId: Int, packageName: String, displayId: Int): Boolean =
        info.packageName != packageName || currentDisplayId != displayId

    private fun validateExpectedSession(
        acquiring: Boolean,
        expectedSession: Long,
        generation: Long,
    ): AdbInputReply.Failed? =
        if (!acquiring && (expectedSession < 0 || expectedSession != generation)) {
            AdbInputReply.Failed("stale_input", generation)
        } else {
            null
        }

    private fun missingEditorError(acquiring: Boolean): String = if (acquiring) "input_pending" else "not_found"

    private fun mismatchEditorError(acquiring: Boolean): String = if (acquiring) "stale_input" else "not_found"

    private fun invalidEditor(error: String, generation: Long): AdbInputReply.Failed {
        val connection = currentInputConnection
        val info = currentInputEditorInfo
        val currentDisplay = display
        return AdbInputReply.Failed(
            error = error,
            generation = generation,
            inputStarted = currentInputStarted,
            hasConnection = connection != null,
            inputType = info?.inputType ?: 0,
            packageName = info?.packageName,
            displayId = currentDisplay?.displayId ?: -1,
        )
    }
}
