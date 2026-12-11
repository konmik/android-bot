package com.zoffl.mybot.app.gateway.pi

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PiProcessServiceTest {
    @Test
    fun notificationShowsActualStartupWorkAndIdleAndKeepsTheHostAfterExpiry() = withService { harness ->
        val service = harness.service
        val notifications = service.getSystemService(NotificationManager::class.java)
        val channel = notifications.getNotificationChannel("pi_process")
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertNotNull(shadowOf(service).lastForegroundNotification)
        assertFalse(shadowOf(service).isForegroundStopped)
        assertEquals("Starting Pi", notificationText(service))

        harness.ready.value = Result.Success(Unit)
        runCurrent()
        assertEquals("Pi is idle. Waiting for new work.", notificationText(service))
        advanceTimeBy(BuildConfig.PI_PROCESS_INACTIVITY_TIMEOUT_SECONDS.seconds)
        runCurrent()
        assertTrue(shadowOf(service).isForegroundStopped)

        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 1))
        runCurrent()
        assertTrue(shadowOf(service).isForegroundStopped)

        val server = Messenger(service.onBind(Intent()))
        assertEquals(
            Result.Success(Unit),
            sendLine(server, """{"id":"1","type":"prompt","cwd":"/projects/a/chat"}"""),
        )
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertTrue(shadowOf(service).isForegroundStopped)
        harness.hostOutput.trySend("""{"type":"session","cwd":"/projects/a/chat","data":{"busy":true}}""").getOrThrow()
        runCurrent()
        assertFalse(shadowOf(service).isForegroundStopped)
        assertEquals("Pi is working", notificationText(service))
        advanceTimeBy(10.minutes)
        runCurrent()
        assertFalse(shadowOf(service).isForegroundStopped)
        harness.hostOutput.trySend("""{"type":"session","cwd":"/projects/a/chat","data":{"busy":false}}""").getOrThrow()
        runCurrent()
        assertEquals("Pi is idle. Waiting for new work.", notificationText(service))
        advanceTimeBy(5.minutes)
        runCurrent()
        assertNull(notificationText(service))
        assertFalse(shadowOf(service).isStoppedBySelf)
        verify(exactly = 0) { harness.hostProcess.requestStop() }
    }

    @Test
    fun appVisibilityHidesEvenDuringWorkAndBackgroundRestoresCurrentStatus() = withService { harness ->
        val service = harness.service
        val server = Messenger(service.onBind(Intent()))
        val client = captureClient(mutableListOf())
        sendAttach(server, client, appVisible = true)
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertTrue(shadowOf(service).isForegroundStopped)
        harness.ready.value = Result.Success(Unit)
        harness.hostOutput.trySend("""{"type":"session","cwd":"/projects/a/chat","data":{"busy":true}}""").getOrThrow()
        runCurrent()
        assertNull(notificationText(service))
        advanceTimeBy(10.minutes)
        runCurrent()
        assertNull(notificationText(service))

        sendAppVisibility(server, client, appVisible = false)
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertEquals("Pi is working", notificationText(service))
        sendAppVisibility(server, client, appVisible = true)
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertNull(notificationText(service))
        service.onStartCommand(Intent(), 0, 2)
        assertTrue(shadowOf(service).isForegroundStopped)
        runCurrent()
        assertNull(notificationText(service))
    }

    @Test
    fun latestVisibilityAfterAttachmentIsAppliedAndOldClientsCannotChangeIt() = withService { harness ->
        harness.ready.value = Result.Success(Unit)
        runCurrent()
        val service = harness.service
        val server = Messenger(service.onBind(Intent()))
        val first = captureClient(mutableListOf())
        sendAttach(server, first, appVisible = true)
        sendAppVisibility(server, first, appVisible = false)
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertEquals("Pi is idle. Waiting for new work.", notificationText(service))

        val next = captureClient(mutableListOf())
        sendAttach(server, next, appVisible = false)
        sendAppVisibility(server, first, appVisible = true)
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertEquals("Pi is idle. Waiting for new work.", notificationText(service))
        assertTrue(harness.written.isEmpty())
    }

    @Test
    fun unbindingClearsVisibleStateAndKeepsBackgroundWorkProtected() = withService { harness ->
        harness.ready.value = Result.Success(Unit)
        runCurrent()
        val service = harness.service
        val server = Messenger(service.onBind(Intent()))
        sendAttach(server, captureClient(mutableListOf()), appVisible = true)
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertNull(notificationText(service))
        harness.hostOutput.trySend("""{"type":"session","cwd":"/projects/a/chat","data":{"busy":true}}""").getOrThrow()
        runCurrent()
        assertNull(notificationText(service))

        assertFalse(service.onUnbind(Intent()))
        runCurrent()
        assertEquals("Pi is working", notificationText(service))
        assertFalse(shadowOf(service).isStoppedBySelf)
        verify(exactly = 0) { harness.hostProcess.requestStop() }
    }

    @Test
    fun idleQueriesAndSnapshotsDoNotPostponeExpiryOrRestoreTheNotification() = withService { harness ->
        harness.ready.value = Result.Success(Unit)
        runCurrent()
        val service = harness.service
        val server = Messenger(service.onBind(Intent()))
        advanceTimeBy(4.minutes)
        runCurrent()
        sendLine(server, """{"id":"state","type":"get_state","cwd":"/projects/a/chat"}""")
        shadowOf(Looper.getMainLooper()).idle()
        harness.hostOutput.trySend("""{"type":"session","cwd":"/projects/a/chat","data":{"busy":false}}""").getOrThrow()
        runCurrent()
        advanceTimeBy(1.minutes)
        runCurrent()
        assertNull(notificationText(service))

        sendLine(server, """{"id":"close","type":"close_session","cwd":"/projects/a/chat"}""")
        shadowOf(Looper.getMainLooper()).idle()
        harness.hostOutput.trySend("""{"type":"message","text":"idle update"}""").getOrThrow()
        harness.hostOutput.trySend("""{"type":"session","cwd":"/projects/a/chat","data":{"busy":false}}""").getOrThrow()
        runCurrent()
        assertNull(notificationText(service))
    }

    @Test
    fun bridgesChunkedMessagesAndIgnoresMalformedClientMessages() = withService { harness ->
        val server = Messenger(harness.service.onBind(Intent()))
        val received = mutableListOf<String>()
        val client = captureClient(received)

        assertEquals(Result.Success(Unit), sendAttach(server, client, appVisible = false))
        server.send(Message.obtain(null, 999))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()

        harness.ready.value = Result.Success(Unit)
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("READY"), received)

        val largeCommand = """{"id":"1","type":"prompt","message":"${"x".repeat(40_000)}"}"""
        assertEquals(Result.Success(Unit), sendLine(server, largeCommand))
        assertEquals(Result.Success(Unit), sendLine(server, """{"id":"2","type":"close_session","cwd":"/projects/a"}"""))
        assertEquals(Result.Success(Unit), sendLine(server, "not-json"))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertEquals(largeCommand, harness.written[0])

        val largeEvent = """{"type":"message","text":"${"y".repeat(40_000)}"}"""
        harness.hostOutput.trySend(largeEvent).getOrThrow()
        harness.hostOutput.trySend("""{"type":"session","cwd":"/projects/a","data":{"busy":true}}""").getOrThrow()
        harness.hostOutput.trySend("not-json").getOrThrow()
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("LINE:$largeEvent", received[1])
    }

    @Test
    fun survivesDeadClientAndLetsNewClientReconnectToRunningHost() = withService { harness ->
        harness.ready.value = Result.Success(Unit)
        runCurrent()

        val server = Messenger(harness.service.onBind(Intent()))
        var firstSends = 0
        val deadClient = mockk<Messenger> {
            every { send(any()) } answers {
                firstSends += 1
                if (firstSends > 1) throw DeadObjectException()
            }
        }
        assertEquals(Result.Success(Unit), sendAttach(server, deadClient, appVisible = true))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertEquals(1, firstSends)
        assertTrue(shadowOf(harness.service).isForegroundStopped)

        harness.hostOutput.trySend("""{"type":"message","text":"drops-dead-client"}""").getOrThrow()
        runCurrent()
        verify(exactly = 0) { harness.hostProcess.requestStop() }
        assertFalse(shadowOf(harness.service).isStoppedBySelf)
        assertFalse(shadowOf(harness.service).isForegroundStopped)

        val reconnected = mutableListOf<String>()
        val nextClient = captureClient(reconnected)
        assertEquals(Result.Success(Unit), sendAttach(server, nextClient, appVisible = false))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("READY"), reconnected)

        harness.hostOutput.trySend("""{"type":"message","text":"after-reconnect"}""").getOrThrow()
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            listOf("READY", """LINE:{"type":"message","text":"after-reconnect"}"""),
            reconnected,
        )
    }

    @Test
    fun notifiesClientStopsForegroundAndStopsSelfWhenStartupFails() = withService { harness ->
        val server = Messenger(harness.service.onBind(Intent()))
        val received = mutableListOf<String>()
        assertEquals(Result.Success(Unit), sendAttach(server, captureClient(received), appVisible = false))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()

        harness.ready.value = Result.Failure("Runtime missing.")
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("UNAVAILABLE:Runtime missing."), received)
        assertTrue(shadowOf(harness.service).isForegroundStopped)
        assertTrue(shadowOf(harness.service).isStoppedBySelf)

        assertEquals(Service.START_NOT_STICKY, harness.service.onStartCommand(Intent(), 0, 2))
        assertTrue(shadowOf(harness.service).isForegroundStopped)

        val lateMessages = mutableListOf<String>()
        assertEquals(Result.Success(Unit), sendAttach(server, captureClient(lateMessages), appVisible = false))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("UNAVAILABLE:Runtime missing."), lateMessages)
    }

    @Test
    fun stopsForegroundNotifiesClientAndStopsSelfWhenHostExits() = withService { harness ->
        harness.ready.value = Result.Success(Unit)
        runCurrent()

        val server = Messenger(harness.service.onBind(Intent()))
        val received = mutableListOf<String>()
        assertEquals(Result.Success(Unit), sendAttach(server, captureClient(received), appVisible = false))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()

        harness.hostOutput.close()
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("READY", "UNAVAILABLE:Pi closed its output."), received)
        assertTrue(shadowOf(harness.service).isForegroundStopped)
        assertTrue(shadowOf(harness.service).isStoppedBySelf)
    }

    @Test
    fun writeFailureAndBufferOverflowMarkUnavailableAndDestroyNotifiesClient() = withService { harness ->
        harness.ready.value = Result.Success(Unit)
        runCurrent()

        val server = Messenger(harness.service.onBind(Intent()))
        val received = mutableListOf<String>()
        assertEquals(Result.Success(Unit), sendAttach(server, captureClient(received), appVisible = false))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()

        harness.writeResult = Result.Failure("Could not write to Pi.")
        assertEquals(Result.Success(Unit), sendLine(server, """{"type":"prompt"}"""))
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("READY", "UNAVAILABLE:Could not write to Pi."), received)
        assertTrue(shadowOf(harness.service).isStoppedBySelf)

        harness.destroy()
        verify(exactly = 1) { harness.hostProcess.start() }
        verify(exactly = 1) { harness.hostProcess.requestStop() }
        assertTrue(shadowOf(harness.service).isForegroundStopped)
    }

    @Test
    fun clientCommandBufferOverflowMarksHostUnavailableAndStopsSelf() = withService { harness ->
        val server = Messenger(harness.service.onBind(Intent()))
        repeat(300) { index -> sendLine(server, """{"type":"prompt","id":"$index"}""") }
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertTrue(shadowOf(harness.service).isStoppedBySelf)
    }

    @Test
    fun destroyWhileRunningNotifiesClient() = runTest {
        val runningHarness = ServiceHarness(this)
        try {
            runningHarness.create()
            runCurrent()
            runningHarness.ready.value = Result.Success(Unit)
            runCurrent()

            val server = Messenger(runningHarness.service.onBind(Intent()))
            val received = mutableListOf<String>()
            sendAttach(server, captureClient(received), appVisible = false)
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()

            runningHarness.destroy()
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("READY", "UNAVAILABLE:The Pi process stopped."), received)
        } finally {
            runningHarness.destroy()
        }
    }

    private fun notificationText(service: PiProcessService): String? =
        shadowOf(service.getSystemService(NotificationManager::class.java)).getNotification(1)
            ?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private fun captureClient(received: MutableList<String>): Messenger {
        val assembler = PiLineAssembler()
        return Messenger(
            Handler(Looper.getMainLooper()) { message ->
                when (message.what) {
                    IPC_MSG_READY -> received += "READY"
                    IPC_MSG_UNAVAILABLE -> received += "UNAVAILABLE:${message.data.getString(IPC_KEY_ERROR)}"
                    IPC_MSG_LINE -> assembler.appendChunk(message)?.let { received += "LINE:$it" }
                }
                true
            },
        )
    }

    private fun withService(block: suspend TestScope.(ServiceHarness) -> Unit) = runTest {
        val harness = ServiceHarness(this)
        try {
            harness.create()
            runCurrent()
            block(harness)
        } finally {
            harness.destroy()
            runCurrent()
        }
    }

    private class ServiceHarness(scope: TestScope) {
        val ready = MutableStateFlow<Result<Unit, String>?>(null)
        val hostOutput = Channel<String>(Channel.UNLIMITED)
        val written = mutableListOf<String>()
        var writeResult: Result<Unit, String> = Result.Success(Unit)
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        private val dispatchers = mockk<AppDispatchers> {
            every { io } returns dispatcher
            every { main } returns dispatcher
        }
        val hostProcess = mockk<PiHostProcess> {
            every { start() } just runs
            coEvery { awaitReady() } coAnswers { ready.filterNotNull().first() }
            coEvery { readLine() } coAnswers {
                val line = hostOutput.receiveCatching().getOrNull()
                if (line == null) Result.Failure("Pi closed its output.") else Result.Success(line)
            }
            coEvery { writeLine(any()) } coAnswers {
                written += firstArg<String>()
                writeResult
            }
            every { requestStop() } just runs
        }
        private val hostStatus = PiHostStatusStore()
        private val notificationTracker = PiProcessNotificationTracker(hostStatus)
        private val controller = ServiceController.of(
            PiProcessService(hostProcess, hostStatus, notificationTracker, dispatchers),
            Intent(),
        )
        private var destroyed = false

        val service: PiProcessService get() = controller.get()

        fun create() {
            controller.create()
        }

        fun destroy() {
            if (!destroyed) {
                destroyed = true
                controller.destroy()
            }
        }
    }
}
