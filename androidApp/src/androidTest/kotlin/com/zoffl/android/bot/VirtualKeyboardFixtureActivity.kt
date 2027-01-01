package com.zoffl.android.bot

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout

class VirtualKeyboardFixtureActivity : Activity() {
    private lateinit var standardInput: EditText
    private lateinit var customInput: CustomEditableView
    private var standardEdits = 0
    private var customEdits = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(40, 160, 40, 40)
        layout.isFocusableInTouchMode = true
        layout.requestFocus()
        standardInput = EditText(this)
        standardInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        standardInput.imeOptions = EditorInfo.IME_ACTION_SEARCH
        standardInput.hint = "Standard virtual input"
        standardInput.setOnEditorActionListener { _, _, _ -> standardEdits++; report(); true }
        standardInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(text: Editable?) { report() }
        })
        customInput = CustomEditableView(this, onChanged = ::report, onSubmit = { customEdits++; report() })
        customInput.minimumHeight = 140
        customInput.setBackgroundColor(Color.LTGRAY)
        layout.addView(standardInput)
        layout.addView(customInput)
        setContentView(layout)
        layout.viewTreeObserver.addOnGlobalLayoutListener(::report)
    }

    private fun report() {
        val standardPos = IntArray(2)
        val customPos = IntArray(2)
        standardInput.getLocationOnScreen(standardPos)
        customInput.getLocationOnScreen(customPos)
        sendBroadcast(
            Intent(intent.getStringExtra("replyAction"))
                .setPackage(intent.getStringExtra("replyPackage"))
                .putExtra("displayId", display!!.displayId)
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

        val currentText: String
            get() = buffer.toString()

        init {
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP) {
                requestFocus()
                onChanged()
            }
            return true
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isEditable = true
            info.isFocusable = true
            info.isFocused = isFocused
            info.text = buffer.toString()
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT ||
                action == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            ) {
                return false
            }
            return super.performAccessibilityAction(action, arguments)
        }

        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
            if (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_A) {
                allSelected = true
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DEL) {
                if (allSelected) {
                    buffer.clear()
                    allSelected = false
                } else if (buffer.isNotEmpty()) {
                    buffer.deleteCharAt(buffer.length - 1)
                }
                onChanged()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                onSubmit()
                return true
            }
            val codePoint = event.unicodeChar
            if (codePoint != 0) {
                if (allSelected) {
                    buffer.clear()
                    allSelected = false
                }
                buffer.appendCodePoint(codePoint)
                onChanged()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }
    }
}
