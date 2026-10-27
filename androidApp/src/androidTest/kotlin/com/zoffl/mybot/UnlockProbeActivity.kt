package com.zoffl.mybot

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.TextView

class UnlockProbeActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val text = TextView(this)
        text.text = "Scheduled screen action"
        text.textSize = 24f
        setContentView(text)
        sendBroadcast(Intent(intent.getStringExtra("replyAction"))
            .setPackage(intent.getStringExtra("replyPackage"))
            .putExtra("displayId", display!!.displayId))
    }
}
