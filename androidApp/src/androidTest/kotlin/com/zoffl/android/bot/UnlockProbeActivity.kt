package com.zoffl.android.bot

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
        reportLaunch(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        reportLaunch(intent)
    }

    private fun reportLaunch(intent: Intent) {
        sendBroadcast(Intent(intent.getStringExtra("replyAction"))
            .setPackage(intent.getStringExtra("replyPackage"))
            .putExtra("displayId", display!!.displayId))
    }
}
