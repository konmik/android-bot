package com.zoffl.mybot.app.gateway.pi

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PiServiceConnectionTest {
    @Test
    fun sendsLatestVisibilityOnAttachmentAndChangesWithoutMixingItIntoHostCommands() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = mockk<AppDispatchers> { every { io } returns dispatcher }
        var binding: ServiceConnection? = null
        val app = mockk<Application> {
            every { packageName } returns "com.zoffl.mybot.app"
            every { startForegroundService(any()) } returns ComponentName("com.zoffl.mybot.app", "Pi")
            every { bindService(any(), any(), Context.BIND_AUTO_CREATE) } answers { binding = secondArg(); true }
            every { unbindService(any()) } just runs
        }
        val received = mutableListOf<Message>()
        val remote = Messenger(Handler(Looper.getMainLooper()) { message ->
            received += Message.obtain(message)
            true
        })
        val connection = PiServiceConnection(app, dispatchers)
        try {
            connection.setAppVisible(true)
            runCurrent()
            assertNotNull(binding)
            binding!!.onServiceConnected(ComponentName("com.zoffl.mybot.app", "Pi"), remote.binder)
            repeat(3) {
                runCurrent()
                shadowOf(Looper.getMainLooper()).idle()
            }
            val attachment = received.first { it.what == IPC_MSG_ATTACH }
            assertTrue(attachment.data.getBoolean(IPC_KEY_APP_VISIBLE))
            assertTrue(received.last { it.what == IPC_MSG_APP_VISIBILITY }.data.getBoolean(IPC_KEY_APP_VISIBLE))

            connection.setAppVisible(false)
            connection.setAppVisible(true)
            connection.setAppVisible(false)
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            val hidden = received.last { it.what == IPC_MSG_APP_VISIBILITY }
            assertFalse(hidden.data.getBoolean(IPC_KEY_APP_VISIBLE))
            assertEquals(attachment.replyTo, hidden.replyTo)

            sendReady(attachment.replyTo)
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            assertEquals(Result.Success(Unit), connection.awaitReady())
            val command = """{"id":"state","type":"get_state","cwd":"/projects/a/chat"}"""
            assertEquals(Result.Success(Unit), connection.sendRawLine(command))
            shadowOf(Looper.getMainLooper()).idle()
            val assembler = PiLineAssembler()
            assertEquals(listOf(command), received.filter { it.what == IPC_MSG_LINE }.mapNotNull(assembler::appendChunk))
        } finally {
            binding?.onServiceDisconnected(ComponentName("com.zoffl.mybot.app", "Pi"))
            runCurrent()
        }
        verify(exactly = 1) { app.unbindService(binding!!) }
    }

    @Test
    fun visibilityDeliveryFailureClosesTheConnectionAndUnbinds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = mockk<AppDispatchers> { every { io } returns dispatcher }
        var binding: ServiceConnection? = null
        val app = mockk<Application> {
            every { packageName } returns "com.zoffl.mybot.app"
            every { startForegroundService(any()) } returns ComponentName("com.zoffl.mybot.app", "Pi")
            every { bindService(any(), any(), Context.BIND_AUTO_CREATE) } answers { binding = secondArg(); true }
            every { unbindService(any()) } just runs
        }
        var sends = 0
        val binder = mockk<IBinder> {
            every { queryLocalInterface(any()) } returns null
            every { transact(any(), any(), any(), any()) } answers {
                sends += 1
                if (sends > 1) throw DeadObjectException()
                true
            }
        }
        val connection = PiServiceConnection(app, dispatchers)
        runCurrent()
        binding!!.onServiceConnected(ComponentName("com.zoffl.mybot.app", "Pi"), binder)
        runCurrent()
        assertEquals("Could not write to Pi.", connection.awaitUnavailable())
        assertEquals(Result.Failure("Could not write to Pi."), connection.awaitReady())
        verify(exactly = 1) { app.unbindService(binding!!) }
    }
}
