package com.zoffl.mybot.stateful.device

import android.os.Bundle
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.fold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

data class AdbInputMethodState(val generation: Long = 0)

interface AdbInputEditor {
    fun displayId(): Int?
    fun switchKeyboard(previous: String)
    fun applyInput(args: Bundle): Result<Bundle, Bundle>
}

class AdbInputSession(private val leases: AdbInputLeases) {
    @Volatile private var active: AdbInputEditor? = null
    private val mutableState = MutableStateFlow(AdbInputMethodState())
    val state: StateFlow<AdbInputMethodState> = mutableState.asStateFlow()

    fun attach(editor: AdbInputEditor) { active = editor }

    fun detach(editor: AdbInputEditor) { if (active === editor) active = null }

    fun advance(): Long = mutableState.updateAndGet { it.copy(generation = it.generation + 1) }.generation

    fun recover(previous: String, current: String?, expected: String) {
        val editor = active
        if (editor?.displayId() == 0 && expected == current && previous.isNotEmpty() && previous != "null") {
            try { editor.switchKeyboard(previous) } catch (_: RuntimeException) { }
        }
    }

    fun apply(args: Bundle): Bundle {
        val owner = args.getString("inputOwner", "")!!
        val token = args.getString("inputLease", "")!!
        val reply = when {
            !leases.isValid(owner, token) -> Bundle().apply { putString("error", "cancelled") }
            else -> active?.applyInput(args)?.fold({ it }, { it }) ?: Bundle().apply {
                putString("error", if (args.getString("operation") == "session") "input_pending" else "stale_input")
            }
        }
        return reply.apply { putLong("generation", state.value.generation) }
    }
}
