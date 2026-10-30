package com.zoffl.mybot.device

import android.inputmethodservice.InputMethodService
import com.zoffl.mybot.result.Result
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.widget.TextView
import com.zoffl.mybot.result.fold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

data class AdbInputMethodState(val generation: Long = 0)

class AdbInputMethod : InputMethodService() {
    private var session = 0L

    override fun onCreate() {
        super.onCreate()
        active = this
    }

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        session = mutableState.updateAndGet { it.copy(generation = it.generation + 1) }.generation
        active = this
    }

    override fun onFinishInput() {
        session = mutableState.updateAndGet { it.copy(generation = it.generation + 1) }.generation
        super.onFinishInput()
    }

    override fun onCreateInputView(): View = TextView(this).apply { minimumHeight = 1 }

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return true
    }

    private fun applyInput(args: Bundle): Result<Bundle, Bundle> {
        val result = Bundle()
        val connection = currentInputConnection
        val info = currentInputEditorInfo
        val display = display
        if (!currentInputStarted || connection == null || info == null || info.inputType == 0 ||
            info.packageName != args.getString("package") || display == null || display.displayId != args.getInt("displayId")) {
            result.putString("error", "not_found")
            result.putBoolean("inputStarted", currentInputStarted)
            result.putBoolean("hasConnection", connection != null)
            result.putInt("inputType", info?.inputType ?: 0)
            result.putString("package", info?.packageName)
            result.putInt("displayId", display?.displayId ?: -1)
            return Result.Failure(result)
        }
        val operation = args.getString("operation")
        val expected = args.getLong("session", -1)
        if (expected != -1L && expected != session) {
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

    companion object {
        @Volatile private var active: AdbInputMethod? = null
        private val mutableState = MutableStateFlow(AdbInputMethodState())
        val state = mutableState.asStateFlow()

        fun recover(previous: String, current: String?, expected: String) {
            val input = active
            if (input?.display?.displayId == 0 && expected == current && previous.isNotEmpty() && previous != "null") {
                try { input.switchInputMethod(previous) } catch (_: RuntimeException) { }
            }
        }

        fun apply(args: Bundle): Bundle {
            val input = active ?: return Bundle().apply {
                putString("error", "not_found")
                putLong("generation", state.value.generation)
            }
            return if (args.getString("operation") == "session") {
                input.applyInput(args).fold({ it }, { it }).apply { putLong("generation", state.value.generation) }
            } else {
                AdbInputLeases.apply(args.getString("inputOwner", "")!!, args.getString("inputLease", "")!!) { input.applyInput(args) }.fold({ it }, { it })
            }
        }
    }
}
