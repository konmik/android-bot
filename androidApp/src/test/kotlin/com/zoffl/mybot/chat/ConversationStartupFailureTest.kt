package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConversationStartupFailureTest {
    @Test
    fun failedOrCancelledFactoryEndsStartupAndReleasesItsOwner() = runBlocking {
        for (cancelled in listOf(false, true)) {
            val owner = CompletableDeferred<String>()
            val session = ConversationSession { registered ->
                owner.complete(registered)
                if (cancelled) throw CancellationException("factory cancelled")
                Result.Failure("factory failed")
            }
            try {
                val failed = withTimeout(5000) { session.state.first { it.phase == ChatPhase.Failed } }
                assertEquals(if (cancelled) "factory cancelled" else "factory failed", failed.error)
                assertEquals("invalid_owner", DeviceControl.displayPolicy(owner.await()).assertFailure().code)
                assertFalse(session.send("prompt"))
                session.close()
                session.close()
                session.awaitClosed("unused-startup").assertSuccess()
            } finally { session.close() }
        }
    }
}
