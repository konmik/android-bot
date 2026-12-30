package com.zoffl.android.bot

import android.inputmethodservice.InputMethodService
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import com.zoffl.android.bot.gateway.device.AdbInputGateway

class AdbInputMethod(
    private val inputGateway: AdbInputGateway,
) : InputMethodService() {
    override fun onCreate() {
        super.onCreate()
        inputGateway.onServiceCreated(this)
    }

    override fun onDestroy() {
        inputGateway.onServiceDestroyed(this)
        super.onDestroy()
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        inputGateway.onInputStarted()
    }

    override fun onFinishInput() {
        inputGateway.onInputFinished()
        super.onFinishInput()
    }

    override fun onCreateInputView(): View = TextView(this).apply { minimumHeight = 1 }

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return true
    }
}
