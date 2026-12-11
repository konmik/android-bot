package com.zoffl.mybot.app.gateway.pi

import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.getOrElse
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val INCOMING_BUFFER_CAPACITY = 256
private const val STOPPED_ERROR = "The Pi process stopped."
private const val CONNECT_FAILED_ERROR = "Could not connect to the Pi process."
private const val WRITE_FAILED_ERROR = "Could not write to Pi."
private const val BUFFER_OVERFLOW_ERROR = "The Pi process output buffer overflowed."

private sealed interface ConnectionStatus {
    data object Connecting : ConnectionStatus
    data object Attached : ConnectionStatus
    data object Ready : ConnectionStatus
    data class Unavailable(val error: String) : ConnectionStatus
}

private data class ClientConnectionState(
    val status: ConnectionStatus = ConnectionStatus.Connecting,
    val appVisible: Boolean = false,
)

class PiServiceConnection(
    private val app: Application,
    private val dispatchers: AppDispatchers,
) {
    private val statusState = MutableStateFlow(ClientConnectionState())
    private val incomingChannel = Channel<String>(INCOMING_BUFFER_CAPACITY)
    private val writeMutex = Mutex()
    private val serverMessenger = AtomicReference<Messenger?>(null)
    private val assembler = PiLineAssembler()
    private val clientMessenger = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            handleServiceMessage(message)
            true
        },
    )
    private val scope = CoroutineScope(Job() + dispatchers.io)

    init {
        scope.launch { runConnection() }
        scope.launch { synchronizeAppVisibility() }
    }

    fun setAppVisible(visible: Boolean) {
        statusState.update { it.copy(appVisible = visible) }
    }

    fun observeLines(): Flow<String> = flow {
        for (line in incomingChannel) {
            if (statusState.value.status is ConnectionStatus.Unavailable) break
            emit(line)
        }
    }

    suspend fun awaitReady(): Result<Unit, String> = statusState.mapNotNull { current ->
        when (val status = current.status) {
            ConnectionStatus.Ready -> Result.Success(Unit)
            is ConnectionStatus.Unavailable -> Result.Failure(status.error)
            ConnectionStatus.Connecting, ConnectionStatus.Attached -> null
        }
    }.first()

    suspend fun awaitUnavailable(): String =
        statusState.mapNotNull { it.status as? ConnectionStatus.Unavailable }.first().error

    suspend fun sendRawLine(line: String): Result<Unit, String> = withContext(dispatchers.io) {
        writeMutex.withLock {
            val current = statusState.value.status
            if (current is ConnectionStatus.Unavailable) {
                return@withLock Result.Failure(current.error)
            }
            val remote = serverMessenger.get() ?: return@withLock Result.Failure(WRITE_FAILED_ERROR)
            if (sendLine(remote, line) is Result.Failure) {
                markUnavailable(WRITE_FAILED_ERROR)
                Result.Failure(WRITE_FAILED_ERROR)
            } else {
                Result.Success(Unit)
            }
        }
    }

    private suspend fun runConnection() {
        val intent = Intent(app, PiProcessService::class.java)
        val started = startForegroundServiceSafely(intent)
        if (started is Result.Failure) {
            markUnavailable(started.error)
            return
        }
        bindAndMonitor(intent)
    }

    private fun startForegroundServiceSafely(intent: Intent): Result<Unit, String> =
        captureResult("Could not start the Pi process.") {
            try {
                app.startForegroundService(intent)
            } catch (_: ForegroundServiceStartNotAllowedException) {
            }
        }

    private suspend fun bindAndMonitor(intent: Intent) {
        val connected = Channel<Messenger>(Channel.CONFLATED)
        val disconnected = Channel<String>(Channel.CONFLATED)
        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) disconnected.trySend(CONNECT_FAILED_ERROR)
                else connected.trySend(Messenger(service))
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                disconnected.trySend(STOPPED_ERROR)
            }

            override fun onBindingDied(name: ComponentName?) {
                disconnected.trySend(STOPPED_ERROR)
            }
        }
        val bound = captureResult("Could not bind to the Pi process.") {
            app.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }.getOrElse {
            markUnavailable(it)
            return
        }
        if (!bound) {
            markUnavailable(CONNECT_FAILED_ERROR)
            return
        }
        try {
            monitorBoundConnection(connected, disconnected)
        } finally {
            captureResult("Could not unbind from the Pi process.") { app.unbindService(serviceConnection) }
        }
    }

    private suspend fun monitorBoundConnection(connected: Channel<Messenger>, disconnected: Channel<String>) {
        val remote = select {
            disconnected.onReceive { Result.Failure(it) }
            connected.onReceive { Result.Success(it) }
        }.getOrElse {
            markUnavailable(it)
            return
        }
        val attached = attachToRemote(remote)
        if (attached is Result.Failure) {
            markUnavailable(attached.error)
            return
        }
        markUnavailable(disconnected.receive())
    }

    private suspend fun attachToRemote(remote: Messenger): Result<Unit, String> = writeMutex.withLock {
        val sent = sendAttach(remote, clientMessenger, statusState.value.appVisible)
        if (sent is Result.Failure) return@withLock sent
        serverMessenger.set(remote)
        statusState.update { if (it.status == ConnectionStatus.Connecting) it.copy(status = ConnectionStatus.Attached) else it }
        Result.Success(Unit)
    }

    private suspend fun synchronizeAppVisibility() {
        statusState.mapNotNull { current ->
            current.appVisible.takeIf { current.status == ConnectionStatus.Attached || current.status == ConnectionStatus.Ready }
        }.distinctUntilChanged().collect { visible ->
            writeMutex.withLock {
                val remote = serverMessenger.get() ?: return@withLock
                if (sendAppVisibility(remote, clientMessenger, visible) is Result.Failure) {
                    markUnavailable(WRITE_FAILED_ERROR)
                }
            }
        }
    }

    private fun handleServiceMessage(message: Message) {
        when (message.what) {
            IPC_MSG_READY -> markReady()
            IPC_MSG_UNAVAILABLE -> markUnavailable(message.data.getString(IPC_KEY_ERROR) ?: STOPPED_ERROR)
            IPC_MSG_LINE -> enqueueIncomingLine(message)
        }
    }

    private fun markReady() {
        statusState.update { if (it.status is ConnectionStatus.Unavailable) it else it.copy(status = ConnectionStatus.Ready) }
    }

    private fun enqueueIncomingLine(message: Message) {
        val line = assembler.appendChunk(message) ?: return
        val sent = incomingChannel.trySend(line)
        if (sent.isFailure && !sent.isClosed) markUnavailable(BUFFER_OVERFLOW_ERROR)
    }

    private fun markUnavailable(error: String) {
        statusState.update { current ->
            if (current.status is ConnectionStatus.Unavailable) current else current.copy(status = ConnectionStatus.Unavailable(error))
        }
        serverMessenger.set(null)
        incomingChannel.close()
        scope.cancel()
    }
}
