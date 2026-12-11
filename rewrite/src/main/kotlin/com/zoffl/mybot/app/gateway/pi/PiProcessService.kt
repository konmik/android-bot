package com.zoffl.mybot.app.gateway.pi

import android.R as AndroidR
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.zoffl.mybot.app.MainActivity
import com.zoffl.mybot.app.R
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.getOrElse
import com.zoffl.mybot.app.util.getOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

private const val NOTIFICATION_CHANNEL_ID = "pi_process"
private const val NOTIFICATION_ID = 1
private const val CLIENT_LINE_BUFFER_CAPACITY = 256
private const val SERVICE_STOPPED_ERROR = "The Pi process stopped."
private const val CLIENT_BUFFER_OVERFLOW_ERROR = "Too many pending messages for the Pi process."
private const val CLIENT_DETACHED = 0

@Serializable
private data class ActivityBusyPayload(val busy: Boolean = false)

@Serializable
private data class ActivityHeader(
    val type: String,
    val cwd: String? = null,
    val data: ActivityBusyPayload? = null,
)

class PiProcessService(
    private val hostProcess: PiHostProcess,
    private val hostStatus: PiHostStatusStore,
    private val notificationTracker: PiProcessNotificationTracker,
    private val dispatchers: AppDispatchers,
) : Service() {
    private val scope = CoroutineScope(Job() + dispatchers.main)
    private val clientWriteMutex = Mutex()
    private val clientUpdates = Channel<Message>(CLIENT_LINE_BUFFER_CAPACITY)
    private val incomingLines = Channel<String>(CLIENT_LINE_BUFFER_CAPACITY)
    private val overflowError = AtomicReference<String?>(null)
    private val assembler = PiLineAssembler()
    private val serverMessenger = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            handleClientMessage(message)
            true
        },
    )
    private var client: Messenger? = null
    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        hostStatus.resetForStart()
        createNotificationChannel()
        startForegroundNotification(PiNotificationActivity.Starting)
        hostProcess.start()
        scope.launch { notificationTracker.trackNotificationVisibility() }
        scope.launch { observeNotificationState() }
        scope.launch(dispatchers.io) { acceptClients() }
        scope.launch(dispatchers.io) { forwardClientLines() }
        scope.launch(dispatchers.io) { runHostUntilExit() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification(piNotificationActivity(hostStatus.state.value))
        if (notificationTracker.state.value is PiNotificationState.Hidden) stopForegroundNotification()
        if (hostStatus.state.value.phase is PiHostPhase.Unavailable) {
            stopForegroundNotification()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = serverMessenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        enqueueClientUpdate(Message.obtain(null, CLIENT_DETACHED))
        return false
    }

    override fun onDestroy() {
        if (hostStatus.tryMarkUnavailable(SERVICE_STOPPED_ERROR)) {
            closeChannelsAndNotifyClient(SERVICE_STOPPED_ERROR)
        } else {
            clientUpdates.close()
            incomingLines.close()
        }
        hostProcess.requestStop()
        scope.cancel()
        stopForegroundNotification()
        super.onDestroy()
    }

    private suspend fun observeNotificationState() {
        notificationTracker.state.collect { state ->
            when (state) {
                is PiNotificationState.Visible -> startForegroundNotification(state.activity)
                PiNotificationState.Hidden -> stopForegroundNotification()
            }
        }
    }

    private suspend fun acceptClients() {
        for (update in clientUpdates) {
            clientWriteMutex.withLock {
                when (update.what) {
                    IPC_MSG_ATTACH -> update.replyTo?.let { attachLocked(it, update.data.getBoolean(IPC_KEY_APP_VISIBLE)) }
                    IPC_MSG_APP_VISIBILITY -> update.replyTo?.let { source ->
                        if (source.binder == client?.binder) hostStatus.setAppVisible(update.data.getBoolean(IPC_KEY_APP_VISIBLE))
                    }
                    CLIENT_DETACHED -> {
                        client = null
                        hostStatus.setAppVisible(false)
                    }
                }
            }
        }
    }

    private fun attachLocked(replyTo: Messenger, appVisible: Boolean) {
        val phase = hostStatus.state.value.phase
        if (phase is PiHostPhase.Unavailable) {
            sendUnavailable(replyTo, phase.error)
            return
        }
        client = replyTo
        if (phase is PiHostPhase.Ready && sendReady(replyTo) is Result.Failure) client = null
        hostStatus.setAppVisible(appVisible && client != null)
    }

    private suspend fun forwardClientLines() {
        while (true) {
            val line = incomingLines.receiveCatching().getOrNull() ?: run {
                overflowError.get()?.let { markHostUnavailable(it) }
                return
            }
            val written = hostProcess.writeLine(line)
            if (written is Result.Failure) {
                markHostUnavailable(written.error)
                return
            }
        }
    }

    private suspend fun runHostUntilExit() {
        val ready = hostProcess.awaitReady()
        if (ready is Result.Failure) {
            markHostUnavailable(ready.error)
            return
        }
        if (hostStatus.tryMarkReady()) sendToActiveClient { sendReady(it) }
        streamHostOutput()
    }

    private suspend fun streamHostOutput() {
        while (true) {
            val line = hostProcess.readLine().getOrElse { error ->
                markHostUnavailable(error)
                return
            }
            recordHostLineActivity(line)
            sendToActiveClient { sendLine(it, line) }
        }
    }

    private suspend inline fun sendToActiveClient(send: (Messenger) -> Result<Unit, String>) {
        clientWriteMutex.withLock {
            if (hostStatus.state.value.phase is PiHostPhase.Unavailable) return@withLock
            val target = client ?: return@withLock
            if (send(target) is Result.Failure) {
                client = null
                hostStatus.setAppVisible(false)
            }
        }
    }

    private suspend fun markHostUnavailable(error: String) {
        if (!hostStatus.tryMarkUnavailable(error)) return
        notifyClientUnavailable(error)
        withContext(dispatchers.main) {
            stopForegroundNotification()
            stopSelf()
        }
    }

    private fun failAndStopService(error: String) {
        if (!hostStatus.tryMarkUnavailable(error)) return
        closeChannelsAndNotifyClient(error)
        hostProcess.requestStop()
        stopForegroundNotification()
        stopSelf()
    }

    private fun closeChannelsAndNotifyClient(error: String) {
        clientUpdates.close()
        incomingLines.close()
        CoroutineScope(Job() + dispatchers.io).launch { notifyClientUnavailable(error) }
    }

    private suspend fun notifyClientUnavailable(error: String) {
        clientWriteMutex.withLock {
            val target = client
            client = null
            if (target != null) sendUnavailable(target, error)
        }
    }

    private fun recordHostLineActivity(line: String) {
        val header = decodeActivityHeader(line) ?: return
        if (header.type == "session") recordSessionBusyHeader(header)
    }

    private fun recordSessionBusyHeader(header: ActivityHeader) {
        val directory = header.cwd ?: return
        val payload = header.data ?: return
        hostStatus.recordSessionBusy(directory, payload.busy)
    }

    private fun handleClientMessage(message: Message) {
        when (message.what) {
            IPC_MSG_ATTACH -> {
                assembler.clear()
                enqueueClientUpdate(Message.obtain(message))
            }
            IPC_MSG_APP_VISIBILITY -> enqueueClientUpdate(Message.obtain(message))
            IPC_MSG_LINE -> enqueueClientLine(message)
        }
    }

    private fun enqueueClientUpdate(message: Message) {
        val sent = clientUpdates.trySend(message)
        if (sent.isFailure && !sent.isClosed) failAndStopService(CLIENT_BUFFER_OVERFLOW_ERROR)
    }

    private fun enqueueClientLine(message: Message) {
        val line = assembler.appendChunk(message) ?: return
        val sent = incomingLines.trySend(line)
        if (sent.isFailure && !sent.isClosed) {
            overflowError.compareAndSet(null, CLIENT_BUFFER_OVERFLOW_ERROR)
            incomingLines.close()
        }
    }

    private fun createNotificationChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.pi_process_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun startForegroundNotification(activity: PiNotificationActivity) {
        val started = captureResult("Could not start foreground notification.") {
            if (foreground) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(activity))
            else runStartForeground(activity)
        }
        if (started is Result.Failure) failAndStopService(started.error)
    }

    private fun runStartForeground(activity: PiNotificationActivity) {
        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(activity),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
            foreground = true
        } catch (_: ForegroundServiceStartNotAllowedException) {
        }
    }

    private fun stopForegroundNotification() {
        if (!foreground) return
        captureResult("") { stopForeground(STOP_FOREGROUND_REMOVE) }
        foreground = false
    }

    private fun buildNotification(activity: PiNotificationActivity): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val textResource = when (activity) {
            PiNotificationActivity.Starting -> R.string.pi_process_notification_starting
            PiNotificationActivity.Working -> R.string.pi_process_notification_working
            PiNotificationActivity.Idle -> R.string.pi_process_notification_idle
        }
        return Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(AndroidR.drawable.stat_notify_chat)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(textResource))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}

private fun decodeActivityHeader(line: String): ActivityHeader? =
    captureResult("") { appJson.decodeFromString<ActivityHeader>(line) }.getOrNull()
