package com.zoffl.mybot.app.gateway.pi

import android.app.Application
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.zoffl.mybot.app.util.Result
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PiProcessIpcTest {
    @Test
    fun sendsAndReassemblesSingleEmptyMultiChunkLinesAndClearDiscardsPartial() {
        val received = mutableListOf<Message>()
        val target = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                received += Message.obtain(message)
                true
            },
        )
        val assembler = PiLineAssembler()

        assertEquals(Result.Success(Unit), sendLine(target, ""))
        assertEquals(Result.Success(Unit), sendLine(target, "hello"))
        val large = "a".repeat(32_768) + "b".repeat(32_768) + "c"
        assertEquals(Result.Success(Unit), sendLine(target, large))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(5, received.size)
        assertEquals("", assembler.appendChunk(received[0]))
        assertEquals("hello", assembler.appendChunk(received[1]))
        assertNull(assembler.appendChunk(received[2]))
        assertNull(assembler.appendChunk(received[3]))
        assertEquals(large, assembler.appendChunk(received[4]))

        assertNull(assembler.appendChunk(received[2]))
        assembler.clear()
        assertEquals("hello", assembler.appendChunk(received[1]))
        assertNull(assembler.appendChunk(Message.obtain(null, IPC_MSG_LINE)))
    }

    @Test
    fun sendsControlMessagesAndReportsFailureWhenMessengerThrows() {
        val received = mutableListOf<Message>()
        val target = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                received += Message.obtain(message)
                true
            },
        )
        val reply = Messenger(Handler(Looper.getMainLooper()) { true })

        assertEquals(Result.Success(Unit), sendAttach(target, reply, appVisible = true))
        assertEquals(Result.Success(Unit), sendReady(target))
        assertEquals(Result.Success(Unit), sendUnavailable(target, "Host stopped."))
        assertEquals(Result.Success(Unit), sendAppVisibility(target, reply, appVisible = false))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(IPC_MSG_ATTACH, received[0].what)
        assertEquals(reply, received[0].replyTo)
        assertTrue(received[0].data.getBoolean(IPC_KEY_APP_VISIBLE))
        assertEquals(IPC_MSG_READY, received[1].what)
        assertEquals(IPC_MSG_UNAVAILABLE, received[2].what)
        assertEquals("Host stopped.", received[2].data.getString(IPC_KEY_ERROR))
        assertEquals(IPC_MSG_APP_VISIBILITY, received[3].what)
        assertEquals(reply, received[3].replyTo)
        assertFalse(received[3].data.getBoolean(IPC_KEY_APP_VISIBLE))

        val broken = mockk<Messenger> {
            every { send(any()) } throws DeadObjectException()
        }
        assertEquals(Result.Failure("Could not send message to the Pi process."), sendLine(broken, "ping"))
        assertEquals(Result.Failure("Could not send message to the Pi process."), sendReady(broken))
        assertEquals(Result.Failure("Could not send message to the Pi process."), sendUnavailable(broken, "err"))
        assertEquals(Result.Failure("Could not send message to the Pi process."), sendAttach(broken, reply, appVisible = true))
        assertEquals(Result.Failure("Could not send message to the Pi process."), sendAppVisibility(broken, reply, appVisible = true))
    }
}
