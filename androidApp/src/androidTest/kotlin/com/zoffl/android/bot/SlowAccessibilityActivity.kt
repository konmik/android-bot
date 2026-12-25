package com.zoffl.android.bot

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Parcel
import android.os.ResultReceiver
import android.view.ViewTreeObserver
import android.widget.TextView
import java.util.concurrent.CountDownLatch

class SlowAccessibilityActivity : Activity() {
    private val release = CountDownLatch(1)
    private val controls = HandlerThread("screenshot-fixture-controls")

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.getBooleanExtra(FINISH, false)) {
            finish()
            return
        }
        val receiver = intent.getParcelableExtra<ResultReceiver>(RECEIVER)!!
        val main = Handler(Looper.getMainLooper())
        controls.start()
        val controller = object : ResultReceiver(Handler(controls.looper)) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                when (resultCode) {
                    BLOCK -> main.post {
                        receiver.send(BLOCKED, Bundle.EMPTY)
                        release.await()
                        receiver.send(UNBLOCKED, Bundle.EMPTY)
                    }
                    RELEASE -> release.countDown()
                }
            }
        }
        val parcel = Parcel.obtain()
        val remoteController = try {
            controller.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            ResultReceiver.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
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
                    receiver.send(READY, Bundle().apply { putParcelable(CONTROLLER, remoteController) })
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(FINISH, false)) finish()
    }

    override fun onDestroy() {
        release.countDown()
        controls.quitSafely()
        super.onDestroy()
    }

    companion object {
        const val RECEIVER = "receiver"
        const val FINISH = "finish"
        const val RELEASE = 4
        const val CONTROLLER = "controller"
        const val READY = 0
        const val BLOCK = 3
        const val BLOCKED = 1
        const val UNBLOCKED = 2
        const val LABEL = "External app accessibility fixture"
    }
}
