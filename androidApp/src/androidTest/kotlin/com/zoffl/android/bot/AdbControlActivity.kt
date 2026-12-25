package com.zoffl.android.bot

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.view.inputmethod.EditorInfo
import android.view.WindowInsets
import android.text.InputType
import android.widget.PopupWindow
import android.view.ViewGroup
import android.graphics.drawable.ColorDrawable
import android.graphics.Color
import android.view.Gravity

class AdbControlActivity : Activity() {
    private lateinit var lifecycle: TextView
    private var pauses = 0
    private var resumes = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.getBooleanExtra("cleanup", false)) {
            val fixture = ComponentName(this, AdbControlActivity::class.java)
            for (task in getSystemService(ActivityManager::class.java).appTasks) {
                if (fixture == task.taskInfo!!.baseIntent.component) task.finishAndRemoveTask()
            }
            finishAndRemoveTask()
            return
        }
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.isFocusableInTouchMode = true
        layout.requestFocus()
        layout.setPadding(40, 100, 40, 40)
        layout.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(40 + bars.left, 100 + bars.top, 40 + bars.right, 40 + bars.bottom)
            insets
        }
        val input = EditText(this)
        input.contentDescription = "ADB editor"
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        input.imeOptions = EditorInfo.IME_ACTION_SEARCH
        val result = TextView(this)
        result.text = "No editor action"
        input.setOnEditorActionListener { _, action, _ -> result.text = "Editor action $action"; true }
        val button = Button(this)
        button.isAllCaps = false
        button.text = "Tap target"
        val count = TextView(this)
        count.text = "Taps 0"
        var taps = 0
        button.setOnClickListener { count.text = "Taps ${++taps}" }
        button.setOnLongClickListener { count.text = "Held"; true }
        layout.addView(input)
        layout.addView(result)
        layout.addView(button)
        layout.addView(count)
        lifecycle = TextView(this)
        lifecycle.contentDescription = "Activity lifecycle"
        layout.addView(lifecycle)
        val openPopup = Button(this)
        openPopup.isAllCaps = false
        openPopup.text = "Open popup"
        openPopup.setOnClickListener {
            val content = LinearLayout(this)
            content.orientation = LinearLayout.VERTICAL
            content.setPadding(40, 40, 40, 40)
            val editor = EditText(this)
            editor.contentDescription = "Popup editor"
            editor.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            editor.imeOptions = EditorInfo.IME_ACTION_SEARCH
            val close = Button(this)
            close.isAllCaps = false
            close.text = "Close popup"
            content.addView(editor)
            content.addView(close)
            val popup = PopupWindow(content, layout.width - 80, ViewGroup.LayoutParams.WRAP_CONTENT, true)
            popup.setBackgroundDrawable(ColorDrawable(Color.WHITE))
            editor.setOnEditorActionListener { _, id, _ -> result.text = "Popup action $id"; popup.dismiss(); true }
            close.setOnClickListener { popup.dismiss() }
            popup.showAtLocation(layout, Gravity.CENTER, 0, 0)
            editor.requestFocus()
        }
        layout.addView(openPopup)
        setContentView(layout)
    }

    override fun onResume() {
        super.onResume()
        resumes++
        lifecycle.text = "Resumes $resumes Pauses $pauses"
    }

    override fun onPause() {
        pauses++
        lifecycle.text = "Resumes $resumes Pauses $pauses"
        super.onPause()
    }
}
