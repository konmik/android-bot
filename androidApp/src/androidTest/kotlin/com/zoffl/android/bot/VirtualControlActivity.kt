package com.zoffl.android.bot

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout

class VirtualControlActivity : Activity() {
    private lateinit var input: EditText
    private lateinit var button: Button
    private var taps = 0
    private var edits = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(40, 160, 40, 40)
        layout.isFocusableInTouchMode = true
        layout.requestFocus()
        input = EditText(this)
        input.setSingleLine(true)
        input.imeOptions = EditorInfo.IME_ACTION_DONE
        input.hint = "Virtual input"
        button = Button(this)
        button.text = "Tap target"
        button.setOnClickListener { taps++; report() }
        input.setOnEditorActionListener { _, _, _ -> edits++; report(); true }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(text: Editable?) { report() }
        })
        layout.addView(input)
        layout.addView(button)
        setContentView(layout)
        layout.viewTreeObserver.addOnGlobalLayoutListener(::report)
    }

    private fun report() {
        val field = IntArray(2)
        val tap = IntArray(2)
        input.getLocationOnScreen(field)
        button.getLocationOnScreen(tap)
        sendBroadcast(Intent(intent.getStringExtra("replyAction"))
            .setPackage(intent.getStringExtra("replyPackage"))
            .putExtra("displayId", display!!.displayId)
            .putExtra("inputX", field[0] + input.width / 2).putExtra("inputY", field[1] + input.height / 2)
            .putExtra("tapX", tap[0] + button.width / 2).putExtra("tapY", tap[1] + button.height / 2)
            .putExtra("text", input.text.toString()).putExtra("taps", taps).putExtra("edits", edits))
    }
}
