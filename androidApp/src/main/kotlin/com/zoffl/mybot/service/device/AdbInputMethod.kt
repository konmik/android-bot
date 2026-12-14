package com.zoffl.mybot.service.device

import android.inputmethodservice.InputMethodService
import com.zoffl.mybot.util.Result
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.widget.TextView
import com.zoffl.mybot.stateful.device.AdbInputEditor
import com.zoffl.mybot.stateful.device.AdbInputSession

class AdbInputMethod(private val inputSession: AdbInputSession) : InputMethodService(), AdbInputEditor {
    private var session = 0L

    override fun onCreate() {
        super.onCreate()
        inputSession.attach(this)
    }

    override fun onDestroy() {
        inputSession.detach(this)
        super.onDestroy()
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        session = inputSession.advance()
        inputSession.attach(this)
    }

    override fun onFinishInput() {
        session = inputSession.advance()
        super.onFinishInput()
    }

    override fun onCreateInputView(): View = TextView(this).apply { minimumHeight = 1 }

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return true
    }

    override fun displayId(): Int? = display?.displayId

    override fun switchKeyboard(previous: String) { switchInputMethod(previous) }

    override fun applyInput(args: Bundle): Result<Bundle, Bundle> {
        val result = Bundle()
        val connection = currentInputConnection
        val info = currentInputEditorInfo
        val display = display
        val operation = args.getString("operation")
        val acquiring = operation == "session"
        fun invalid(error: String): Result<Bundle, Bundle> {
            result.putString("error", error)
            result.putBoolean("inputStarted", currentInputStarted)
            result.putBoolean("hasConnection", connection != null)
            result.putInt("inputType", info?.inputType ?: 0)
            result.putString("package", info?.packageName)
            result.putInt("displayId", display?.displayId ?: -1)
            return Result.Failure(result)
        }
        if (!currentInputStarted || info == null || display == null) return invalid(if (acquiring) "input_pending" else "not_found")
        if (acquiring && session <= args.getLong("afterSession", -1)) return invalid("stale_input")
        if (info.packageName != args.getString("package") || display.displayId != args.getInt("displayId")) return invalid(if (acquiring) "stale_input" else "not_found")
        if (info.inputType == 0) return invalid("not_found")
        if (connection == null) return invalid(if (acquiring) "input_pending" else "not_found")
        val expected = args.getLong("session", -1)
        if (((operation == "type" || operation == "editor-action") && expected < 0) ||
            (expected != -1L && expected != session)) {
            result.putString("error", "stale_input")
            return Result.Failure(result)
        }
        if (operation == "session") {
            result.putLong("session", session)
            return Result.Success(result)
        }
        var performed = false
        if (operation == "type") {
            val before = connection.getExtractedText(ExtractedTextRequest(), 0)
            if (before == null) {
                result.putString("error", "stale_input")
                return Result.Failure(result)
            }
            if (before.text != null && before.startOffset == 0 && before.partialStartOffset < 0) {
                val value = args.getString("value", "")
                if (connection.replaceText(0, before.text.length, value, 1, null)) {
                    val after = connection.getExtractedText(ExtractedTextRequest(), 0)
                    if (after == null) {
                        result.putString("error", "stale_input")
                        return Result.Failure(result)
                    }
                    performed = after.startOffset == 0 && after.partialStartOffset < 0 && TextUtils.equals(value, after.text)
                }
            }
        } else if (operation == "editor-action") {
            val action = if (info.actionId != 0) info.actionId else info.imeOptions and EditorInfo.IME_MASK_ACTION
            performed = connection.performEditorAction(action)
        }
        if (!performed) result.putString("error", "action_failed")
        return if (performed) Result.Success(result) else Result.Failure(result)
    }
}
