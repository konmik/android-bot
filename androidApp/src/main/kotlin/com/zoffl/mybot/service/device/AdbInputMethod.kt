package com.zoffl.mybot.service.device

import android.inputmethodservice.InputMethodService
import android.text.TextUtils
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.widget.TextView
import com.zoffl.mybot.stateful.device.AdbInputCommand
import com.zoffl.mybot.stateful.device.AdbInputReply
import com.zoffl.mybot.stateful.device.AdbInputSession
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
    private var handledRequestId = 0L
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
                state.activeRequest?.let { req ->
                    if (req.id != handledRequestId) {
                        handledRequestId = req.id
                        inputSession.completeRequest(req.id, execute(req.command, state.generation))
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

    private fun execute(command: AdbInputCommand, generation: Long): AdbInputReply {
        val connection = currentInputConnection
        val info = currentInputEditorInfo
        val currentDisplay = display
        val acquiring = command is AdbInputCommand.Session
        fun invalid(error: String) = AdbInputReply.Failed(
            error = error, generation = generation, inputStarted = currentInputStarted,
            hasConnection = connection != null, inputType = info?.inputType ?: 0,
            packageName = info?.packageName, displayId = currentDisplay?.displayId ?: -1,
        )
        if (!currentInputStarted || info == null || currentDisplay == null) return invalid(if (acquiring) "input_pending" else "not_found")
        if (command is AdbInputCommand.Session && generation <= command.afterSession) return invalid("stale_input")
        val targetPackage = when (command) {
            is AdbInputCommand.Session -> command.packageName
            is AdbInputCommand.Type -> command.packageName
            is AdbInputCommand.EditorAction -> command.packageName
        }
        val targetDisplayId = when (command) {
            is AdbInputCommand.Session -> command.displayId
            is AdbInputCommand.Type -> command.displayId
            is AdbInputCommand.EditorAction -> command.displayId
        }
        if (info.packageName != targetPackage || currentDisplay.displayId != targetDisplayId) return invalid(if (acquiring) "stale_input" else "not_found")
        if (info.inputType == 0) return invalid("not_found")
        if (connection == null) return invalid(if (acquiring) "input_pending" else "not_found")
        val expected = when (command) {
            is AdbInputCommand.Session -> -1L
            is AdbInputCommand.Type -> command.expectedSession
            is AdbInputCommand.EditorAction -> command.expectedSession
        }
        if (!acquiring && (expected < 0 || expected != generation)) return AdbInputReply.Failed("stale_input", generation)
        if (acquiring) return AdbInputReply.Session(generation, generation)
        var performed = false
        when (command) {
            is AdbInputCommand.Type -> {
                val before = connection.getExtractedText(ExtractedTextRequest(), 0)
                    ?: return AdbInputReply.Failed("stale_input", generation)
                if (before.text != null && before.startOffset == 0 && before.partialStartOffset < 0) {
                    if (connection.replaceText(0, before.text.length, command.value, 1, null)) {
                        val after = connection.getExtractedText(ExtractedTextRequest(), 0)
                            ?: return AdbInputReply.Failed("stale_input", generation)
                        performed = after.startOffset == 0 && after.partialStartOffset < 0 && TextUtils.equals(command.value, after.text)
                    }
                }
            }
            is AdbInputCommand.EditorAction -> {
                val action = if (info.actionId != 0) info.actionId else info.imeOptions and EditorInfo.IME_MASK_ACTION
                performed = connection.performEditorAction(action)
            }
            is AdbInputCommand.Session -> Unit
        }
        return if (performed) AdbInputReply.Performed(generation) else AdbInputReply.Failed("action_failed", generation)
    }
}
