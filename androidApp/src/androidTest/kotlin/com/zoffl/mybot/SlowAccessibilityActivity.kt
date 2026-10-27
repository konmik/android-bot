package com.zoffl.mybot

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.ParcelFileDescriptor
import android.view.ViewTreeObserver
import android.widget.TextView

class SlowAccessibilityActivity : Activity() {
    private var release: ParcelFileDescriptor? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.getBooleanExtra(FINISH, false)) {
            finish()
            return
        }
        val receiver = intent.getParcelableExtra<ResultReceiver>(RECEIVER)!!
        release = intent.getParcelableExtra<ParcelFileDescriptor>(RELEASE)!!
        val controller = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (resultCode != BLOCK) return
                receiver.send(BLOCKED, Bundle.EMPTY)
                ParcelFileDescriptor.AutoCloseInputStream(checkNotNull(release)).use { it.read() }
                receiver.send(UNBLOCKED, Bundle.EMPTY)
            }
        }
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
                    receiver.send(READY, Bundle().apply { putParcelable(CONTROLLER, controller) })
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(FINISH, false)) finish()
    }

    override fun onDestroy() {
        release?.close()
        super.onDestroy()
    }

    companion object {
        const val RECEIVER = "receiver"
        const val FINISH = "finish"
        const val RELEASE = "release"
        const val CONTROLLER = "controller"
        const val READY = 0
        const val BLOCK = 3
        const val BLOCKED = 1
        const val UNBLOCKED = 2
        const val LABEL = "External app accessibility fixture"
    }
}
