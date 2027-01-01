package com.zoffl.android.bot

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.widget.doAfterTextChanged

class VirtualKeyboardFixtureActivity : Activity() {
    private lateinit var standardInput: EditText
    private lateinit var customInput: CustomEditableView
    private var standardEdits = 0
    private var customEdits = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        standardInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, _, _ -> standardEdits++; report(); true }
            doAfterTextChanged { report() }
        }
        customInput = CustomEditableView(this, ::report) { customEdits++; report() }.apply {
            minimumHeight = 140
            setBackgroundColor(Color.LTGRAY)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 160, 40, 40)
            isFocusableInTouchMode = true
            requestFocus()
            addView(standardInput)
            addView(customInput)
        }
        setContentView(layout)
        layout.viewTreeObserver.addOnGlobalLayoutListener(::report)
    }

    private fun report() {
        val standardPos = IntArray(2).also(standardInput::getLocationOnScreen)
        val customPos = IntArray(2).also(customInput::getLocationOnScreen)
        sendBroadcast(
            Intent(intent.getStringExtra("replyAction"))
                .setPackage(intent.getStringExtra("replyPackage"))
                .putExtra("inputX", standardPos[0] + standardInput.width / 2)
                .putExtra("inputY", standardPos[1] + standardInput.height / 2)
                .putExtra("customX", customPos[0] + customInput.width / 2)
                .putExtra("customY", customPos[1] + customInput.height / 2)
                .putExtra("text", standardInput.text.toString())
                .putExtra("customText", customInput.currentText)
                .putExtra("edits", standardEdits)
                .putExtra("customEdits", customEdits),
        )
    }

    private class CustomEditableView(
        context: Context,
        private val onChanged: () -> Unit,
        private val onSubmit: () -> Unit,
    ) : View(context) {
        private val buffer = StringBuilder()
        private var allSelected = false
        val currentText: String get() = buffer.toString()

        init {
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP) { requestFocus(); onChanged() }
            return true
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isEditable = true
            info.isFocusable = true
            info.isFocused = isFocused
            info.text = buffer.toString()
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean =
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT || action == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) false
            else super.performAccessibilityAction(action, arguments)

        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
            when {
                event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_A -> allSelected = true
                keyCode == KeyEvent.KEYCODE_DEL -> {
                    if (allSelected) { buffer.clear(); allSelected = false } else if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.lastIndex)
                    onChanged()
                }
                keyCode == KeyEvent.KEYCODE_ENTER -> onSubmit()
                event.unicodeChar != 0 -> {
                    if (allSelected) { buffer.clear(); allSelected = false }
                    buffer.appendCodePoint(event.unicodeChar)
                    onChanged()
                }
                else -> return super.onKeyDown(keyCode, event)
            }
            return true
        }
    }
}
