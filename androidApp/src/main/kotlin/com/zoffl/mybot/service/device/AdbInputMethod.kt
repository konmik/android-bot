package com.zoffl.mybot.service.device

import android.inputmethodservice.InputMethodService
import android.text.TextUtils
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.widget.TextView
import com.zoffl.mybot.stateful.device.ActiveInputOperation
import com.zoffl.mybot.stateful.device.AdbInputReply
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.stateful.device.activeOperationId
import com.zoffl.mybot.util.AppDispatchers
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
            inputSession.state.collect { state ->
                state.recovery?.let { recovery ->
                    if (recovery.id != handledRecoveryId) {
                        handledRecoveryId = recovery.id
                        if (display?.displayId == 0 && recovery.previous.isNotEmpty() && recovery.previous != "null") {
                            try { switchInputMethod(recovery.previous) } catch (_: RuntimeException) { }
                        }
                        inputSession.clearRecovery(recovery.id)
                    }
                }
                state.activeOperation?.let { operation ->
                    val id = activeOperationId(operation)
                    if (id != handledOperationId) {
                        handledOperationId = id
                        inputSession.completeOperation(id, handleOperation(operation, state.generation))
                    }
                }
            }
        }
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
        val before = connection.getExtractedText(ExtractedTextRequest(), 0)
            ?: return AdbInputReply.Failed("stale_input", generation)
        var performed = false
        if (before.text != null && before.startOffset == 0 && before.partialStartOffset < 0) {
            if (connection.replaceText(0, before.text.length, operation.value, 1, null)) {
                val after = connection.getExtractedText(ExtractedTextRequest(), 0)
                    ?: return AdbInputReply.Failed("stale_input", generation)
                performed = after.startOffset == 0 && after.partialStartOffset < 0 && TextUtils.equals(operation.value, after.text)
            }
        }
        return if (performed) AdbInputReply.Performed(generation) else AdbInputReply.Failed("action_failed", generation)
    }

    private fun performEditorAction(operation: ActiveInputOperation.EditorAction, generation: Long): AdbInputReply {
        val failure = validateEditor(
            packageName = operation.packageName,
            displayId = operation.displayId,
            generation = generation,
            acquiring = false,
            expectedSession = operation.expectedSession,
        )
        if (failure != null) return failure
        val connection = currentInputConnection ?: return invalidEditor("not_found", generation)
        val info = currentInputEditorInfo ?: return invalidEditor("not_found", generation)
        val action = if (info.actionId != 0) info.actionId else info.imeOptions and EditorInfo.IME_MASK_ACTION
        return if (connection.performEditorAction(action)) {
            AdbInputReply.Performed(generation)
        } else {
            AdbInputReply.Failed("action_failed", generation)
        }
    }

    private fun validateEditor(
        packageName: String,
        displayId: Int,
        generation: Long,
        acquiring: Boolean,
        afterSession: Long = -1L,
        expectedSession: Long = -1L,
    ): AdbInputReply.Failed? {
        val connection = currentInputConnection
        val info = currentInputEditorInfo
        val currentDisplay = display
        if (!currentInputStarted || info == null || currentDisplay == null) {
            return invalidEditor(if (acquiring) "input_pending" else "not_found", generation)
        }
        if (acquiring && generation <= afterSession) return invalidEditor("stale_input", generation)
        if (info.packageName != packageName || currentDisplay.displayId != displayId) {
            return invalidEditor(if (acquiring) "stale_input" else "not_found", generation)
        }
        if (info.inputType == 0) return invalidEditor("not_found", generation)
        if (connection == null) return invalidEditor(if (acquiring) "input_pending" else "not_found", generation)
        if (!acquiring && (expectedSession < 0 || expectedSession != generation)) {
            return AdbInputReply.Failed("stale_input", generation)
        }
        return null
    }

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
