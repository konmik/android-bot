package com.zoffl.mybot.stateful.device

import android.os.Bundle
import com.zoffl.mybot.result.fold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import com.zoffl.mybot.device.AdbInputMethod
import com.zoffl.mybot.gateway.device.AdbInputLeases

data class AdbInputMethodState(val generation: Long = 0)

class AdbInputSession(private val leases: AdbInputLeases) {
    @Volatile private var active: AdbInputMethod? = null
    private val mutableState = MutableStateFlow(AdbInputMethodState())
    val state = mutableState.asStateFlow()

    fun attach(input: AdbInputMethod) { active = input }

    fun detach(input: AdbInputMethod) { if (active === input) active = null }

    fun advance(): Long = mutableState.updateAndGet { it.copy(generation = it.generation + 1) }.generation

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
            leases.apply(args.getString("inputOwner", "")!!, args.getString("inputLease", "")!!) { input.applyInput(args) }.fold({ it }, { it })
        }
    }
}
