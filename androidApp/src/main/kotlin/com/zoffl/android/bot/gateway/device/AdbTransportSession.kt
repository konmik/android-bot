package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.BuildConfig
import android.os.Build
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.BufferedReader
import java.io.Closeable
import java.net.Socket
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AdbPendingRequest(
    private val owner: String,
    private val targetGeneration: Long?,
    private val replies: Channel<Result<String, DeviceError>>,
    private var frame: ByteArray?,
) {
    fun owner(): String = owner

    fun targetGeneration(): Long? = targetGeneration

    fun hasUnsentFrame(): Boolean = frame != null

    fun takeFrame(): ByteArray? {
        val current = frame ?: return null
        frame = null
        return current
    }

    fun deliver(result: Result<String, DeviceError>) {
        replies.trySend(result)
        replies.close()
    }
}

class AdbSession(
    private val socket: Socket,
    private val reader: BufferedReader,
) : Closeable {
    private var generation = 0L
    private val pending = mutableMapOf<String, AdbPendingRequest>()
    private val cancelled = mutableSetOf<String>()
    private val outgoing = Channel<Unit>(Channel.CONFLATED)

    fun socket(): Socket = socket

    fun reader(): BufferedReader = reader

    fun generation(): Long = generation

    fun setGeneration(value: Long) {
        generation = value
    }

    fun pendingCount(): Int = pending.size

    fun putPending(id: String, request: AdbPendingRequest) {
        pending[id] = request
        outgoing.trySend(Unit)
    }

    fun removePending(id: String?): AdbPendingRequest? = pending.remove(id)

    fun enqueueCancel(id: String) {
        cancelled.add(id)
        outgoing.trySend(Unit)
    }

    fun failAllPending(error: Result.Failure<DeviceError>) {
        for (request in pending.values) {
            request.deliver(error)
        }
        pending.clear()
    }

    suspend fun forEachOutgoingSignal(block: suspend () -> Unit) {
        for (signal in outgoing) {
            block()
        }
    }

    fun takeNextFrame(): ByteArray? =
        nextCancelFrame() ?: nextPendingFrame()

    private fun nextCancelFrame(): ByteArray? {
        val id = cancelled.firstOrNull() ?: return null
        cancelled.remove(id)
        return appJson.encodeToString(WireCancelAdbRequest(id)).toByteArray(Charsets.UTF_8)
    }

    private fun nextPendingFrame(): ByteArray? {
        for (request in pending.values) {
            val frame = request.takeFrame()
            if (frame != null) return frame
        }
        return null
    }

    fun write(encoded: ByteArray) {
        val output = socket.getOutputStream()
        output.write(encoded)
        output.write('\n'.code)
        output.flush()
    }

    override fun close() {
        outgoing.close()
        captureResult({}) { socket.close() }.handleFailure { }
    }
}

class AdbConnectionAttempt : Closeable {
    private val lock = ReentrantLock()
    private val resources = mutableListOf<Closeable>()
    private var closed = false

    fun isClosed(): Boolean = lock.withLock { closed }

    fun own(resource: Closeable) = lock.withLock {
        if (closed) {
            captureResult({}) { resource.close() }.handleFailure { }
            throw CancellationException("Android debugging setup was cancelled.")
        }
        resources.add(resource)
    }

    fun release(resource: Closeable) {
        lock.withLock { resources.remove(resource) }
    }

    override fun close() {
        val owned = lock.withLock {
            closed = true
            resources.toList().asReversed().also { resources.clear() }
        }
        owned.forEach { captureResult({}) { it.close() }.handleFailure { } }
    }
}

class AdbConnectionManager(private val identity: Pair<PrivateKey, Certificate>) : AbsAdbConnectionManager() {
    init {
        api = Build.VERSION.SDK_INT
        setTimeout(10, TimeUnit.SECONDS)
    }

    override fun getPrivateKey(): PrivateKey = identity.first

    override fun getCertificate(): Certificate = identity.second

    override fun getDeviceName(): String = BuildConfig.APP_NAME
}

class AdbClientHolder(
    private val identityStore: AdbIdentityStore,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val adbLock = Mutex()
    private var adbManager: AdbConnectionManager? = null

    suspend fun isConnected(): Boolean = adbLock.withLock { adbManager?.isConnected == true }

    suspend fun connect(port: Int?, allowAuthorizationPrompt: Boolean): Result<AdbConnectionManager, String> = adbLock.withLock {
        reuseConnectedAdbManager()?.let { return@withLock Result.Success(it) }
        if (port == null) return@withLock Result.Failure("Android debugging disconnected.")
        connectNewAdbManager(port, allowAuthorizationPrompt)
    }

    private fun reuseConnectedAdbManager(): AdbConnectionManager? {
        val previous = adbManager ?: return null
        if (previous.isConnected) return previous
        disconnectManagerQuietly(previous)
        adbManager = null
        return null
    }

    private suspend fun connectNewAdbManager(port: Int, allowAuthorizationPrompt: Boolean): Result<AdbConnectionManager, String> {
        val identity = identityStore.load().getOrElse { return Result.Failure(it) }
        val manager = AdbConnectionManager(identity).apply { isThrowOnUnauthorised = !allowAuthorizationPrompt }
        return try {
            if (runInterruptible(ioDispatcher) { manager.connect("127.0.0.1", port) }) Result.Success(manager)
            else Result.Failure("Android debugging connection failed.")
        } finally {
            finalizeAdbManagerConnection(manager)
        }
    }

    private fun finalizeAdbManagerConnection(manager: AdbConnectionManager) {
        if (manager.isConnected) adbManager = manager
        else disconnectManagerQuietly(manager)
    }

    private fun disconnectManagerQuietly(manager: AdbConnectionManager) {
        captureResult({}) { manager.disconnect() }.handleFailure { }
    }
}

sealed interface AdbIncomingEvent {
    data class TargetTakenOver(val event: AdbTakeoverEvent) : AdbIncomingEvent
    data class Preview(val event: AdbPreviewEvent) : AdbIncomingEvent
}

class AdbIncomingDispatcher {
    fun dispatch(active: AdbSession, value: WireHelperIncomingEvent, line: String): AdbIncomingEvent? = when (value.event) {
        "takeover" -> takeoverEvent(value)
        "preview-inactive" -> AdbIncomingEvent.Preview(AdbPreviewEvent.Inactive)
        "preview-active" -> previewActiveEvent(value)
        else -> deliverPendingReply(active, value.id, line)
    }

    private fun takeoverEvent(value: WireHelperIncomingEvent): AdbIncomingEvent? {
        val owner = value.owner ?: return null
        val generation = value.generation ?: return null
        return AdbIncomingEvent.TargetTakenOver(AdbTakeoverEvent(owner, generation))
    }

    private fun previewActiveEvent(value: WireHelperIncomingEvent): AdbIncomingEvent? {
        val width = positiveAdbDimension(value.width) ?: return null
        val height = positiveAdbDimension(value.height) ?: return null
        return AdbIncomingEvent.Preview(AdbPreviewEvent.Active(width, height))
    }

    private fun deliverPendingReply(active: AdbSession, id: String?, line: String): AdbIncomingEvent? {
        val pending = active.removePending(id) ?: return null
        val result = decodeAdbReply(line)
        val event = replyTakeoverEvent(pending, result)
        pending.deliver(result)
        return event
    }

    private fun replyTakeoverEvent(
        pending: AdbPendingRequest,
        result: Result<String, DeviceError>,
    ): AdbIncomingEvent? {
        val targetGeneration = pending.targetGeneration() ?: return null
        return if (result is Result.Failure && result.error.code == "user_takeover") {
            AdbIncomingEvent.TargetTakenOver(AdbTakeoverEvent(pending.owner(), targetGeneration))
        } else {
            null
        }
    }
}

fun adbSessionLines(active: AdbSession, ioDispatcher: CoroutineDispatcher): Flow<Result<String, DeviceError>> = flow {
    while (true) {
        when (
            val result = readBoundedLine(active.reader(), 16_777_216, DeviceError("adb_failed", "Android debugging response is too large."), ioDispatcher, active)
        ) {
            is Result.Failure -> {
                emit(result)
                break
            }
            is Result.Success -> {
                val line = result.value ?: break
                emit(Result.Success(line))
            }
        }
    }
}
