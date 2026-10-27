package com.zoffl.mybot

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.ViewTreeObserver
import android.widget.TextView

class SlowAccessibilityActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.getBooleanExtra(FINISH, false)) {
            finish()
            return
        }
        val receiver = intent.getParcelableExtra<ResultReceiver>(RECEIVER)!!
        val text = TextView(this)
        text.text = LABEL
        text.textSize = 24f
        text.setPadding(32, 100, 32, 32)
        setContentView(text)
        text.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
            private var drawn = false

            override fun onDraw() {
                if (drawn) return
                drawn = true
                text.post {
                    text.viewTreeObserver.removeOnDrawListener(this)
                    text.postDelayed({
                        receiver.send(BLOCKED, Bundle.EMPTY)
                        SystemClock.sleep(3500)
                        receiver.send(UNBLOCKED, Bundle.EMPTY)
                        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 5000)
                    }, 1000)
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(FINISH, false)) finish()
    }

    companion object {
        const val RECEIVER = "receiver"
        const val FINISH = "finish"
        const val BLOCKED = 1
        const val UNBLOCKED = 2
        const val LABEL = "External app accessibility fixture"
    }
}
