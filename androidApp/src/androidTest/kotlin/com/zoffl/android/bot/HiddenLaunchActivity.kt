package com.zoffl.android.bot

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.text.InputType

class HiddenLaunchActivity : Activity() {
    private var count = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.getBooleanExtra("cleanup", false)) {
            val fixture = ComponentName(this, HiddenLaunchActivity::class.java)
            for (task in getSystemService(ActivityManager::class.java).appTasks) {
                if (fixture == task.taskInfo!!.baseIntent.component) task.finishAndRemoveTask()
            }
            finishAndRemoveTask()
            return
        }
        val label = "Hidden launch fixture $taskId"
        title = label
        setTaskDescription(ActivityManager.TaskDescription(label))
        count = state?.getInt("count") ?: 0
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(40, 120, 40, 40)
        val title = TextView(this)
        title.text = label
        val note = EditText(this)
        note.id = 1001
        note.contentDescription = "Hidden note"
        note.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        val counter = TextView(this)
        counter.text = "Count $count"
        val increment = Button(this)
        increment.isAllCaps = false
        increment.text = "Increment"
        increment.setOnClickListener { counter.text = "Count ${++count}" }
        layout.addView(title)
        layout.addView(note)
        layout.addView(counter)
        layout.addView(increment)
        setContentView(layout)
    }

    override fun onSaveInstanceState(state: Bundle) {
        state.putInt("count", count)
        super.onSaveInstanceState(state)
    }
}
