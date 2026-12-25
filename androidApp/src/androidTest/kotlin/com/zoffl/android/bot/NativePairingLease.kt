package com.zoffl.android.bot

import android.app.UiAutomation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration

data class NativePairingEndpoint(val code: String, val pairingPort: Int, val connectionPort: Int)

private data class NativePairingProgress(
    val code: String? = null,
    val pairingPort: Int = 0,
    val connectionPort: Int = 0,
    val terminated: Boolean = false,
    val keysPublished: Boolean = false,
    val succeeded: Boolean = false,
)

private fun NativePairingProgress.endpoint(): NativePairingEndpoint? = code?.takeIf { it.matches(Regex("[0-9]{6}")) }
    ?.takeIf { pairingPort in 1..65535 && connectionPort in 1..65535 }
    ?.let { NativePairingEndpoint(it, pairingPort, connectionPort) }

suspend fun <T> withNativePairingServer(
    context: Context,
    automation: UiAutomation,
    classpath: String,
    requirePairingSuccess: Boolean = false,
    bodyTimeout: Duration = 10.seconds,
    block: suspend (NativePairingEndpoint) -> T,
): T {
    assertFalse("The native classpath must not contain whitespace", classpath.any(Char::isWhitespace))
    val previousPermissions = (UiAutomation::class.java.getMethod("getAdoptedShellPermissions").invoke(automation) as Set<*>?)?.map { it as String }?.toSet()
    val progress = MutableStateFlow(NativePairingProgress())
    val events = HandlerThread("com.zoffl.android.bot-native-pairing-events")
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(source: Context, intent: Intent) {
            val previous = progress.value
            val status = intent.getIntExtra("status", -1)
            progress.value = when (intent.action) {
                "com.android.server.adb.WIRELESS_DEBUG_PAIRING_RESULT" -> when (status) {
                    0 -> previous.copy(terminated = true)
                    1 -> previous.copy(terminated = true, succeeded = true)
                    3 -> previous.copy(code = intent.getStringExtra("pairing_code"))
                    4 -> previous.copy(pairingPort = intent.getIntExtra("adb_port", 0))
                    else -> previous
                }
                "com.android.server.adb.WIRELESS_DEBUG_STATUS" -> if (status == 4) {
                    previous.copy(connectionPort = intent.getIntExtra("adb_port", 0))
                } else previous
                "com.android.server.adb.WIRELESS_DEBUG_PAIRED_DEVICES" ->
                    if (previous.terminated) previous.copy(keysPublished = true) else previous
                else -> previous
            }
        }
    }
    var permissionAdopted = false
    var registered = false
    var pipes: Array<ParcelFileDescriptor>? = null
    var primary: Throwable? = null
    val frames = mutableListOf<JSONObject>()
    val bytes = ByteArrayOutputStream()
    try {
        withContext(NonCancellable + Dispatchers.IO) {
            automation.adoptShellPermissionIdentity("android.permission.MANAGE_DEBUGGING")
            permissionAdopted = true
            events.start()
            val handler = Handler(events.looper)
            val filter = IntentFilter("com.android.server.adb.WIRELESS_DEBUG_PAIRING_RESULT").apply {
                addAction("com.android.server.adb.WIRELESS_DEBUG_STATUS")
                addAction("com.android.server.adb.WIRELESS_DEBUG_PAIRED_DEVICES")
            }
            context.registerReceiver(receiver, filter, "android.permission.MANAGE_DEBUGGING", handler, Context.RECEIVER_EXPORTED)
            registered = true
            pipes = automation.executeShellCommandRw(
                "env CLASSPATH=$classpath app_process / com.zoffl.android.bot.fixture.NativeAdbPairingServer lease")
        }
        currentCoroutineContext().ensureActive()
        val acquired = checkNotNull(pipes)
        assertEquals("The native pairing lease needs stdout and stdin", 2, acquired.size)
        val endpoint = withTimeout(15.seconds) {
            val started = acquired[0].readNativeFrame(frames, bytes)
                ?: throw EOFException("The native pairing fixture closed before starting.")
            assertFalse(started.toString(), started.has("error"))
            assertEquals(started.toString(), "started", started.getString("event"))
            val initialPort = started.getInt("connectionPort")
            check(Handler(events.looper).post {
                if (progress.value.connectionPort == 0 && initialPort > 0) {
                    progress.value = progress.value.copy(connectionPort = initialPort)
                }
            })
            checkNotNull(progress.first { it.endpoint() != null }.endpoint())
        }
        return withTimeout(bodyTimeout) {
            val result = block(endpoint)
            if (requirePairingSuccess) progress.first { it.succeeded }
            result
        }
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        var cleanupFailure: Throwable? = null
        fun record(failure: Throwable) {
            if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure.addSuppressed(failure)
        }
        withContext(NonCancellable + Dispatchers.IO) {
            pipes?.let { acquired ->
                try { finishNativePairing(acquired, frames, bytes) } catch (failure: Throwable) { record(failure) }
                if (frames.any { it.optString("event") == "started" }) {
                    try { withTimeout(5.seconds) { progress.first { it.keysPublished } } }
                    catch (failure: Throwable) { record(failure) }
                }
            }
            if (registered) {
                try { context.unregisterReceiver(receiver) } catch (failure: Throwable) { record(failure) }
            }
            if (events.isAlive) {
                try { check(events.quitSafely()) } catch (failure: Throwable) { record(failure) }
                try {
                    events.join(2_000)
                    check(!events.isAlive) { "The pairing receiver did not stop." }
                } catch (failure: Throwable) { record(failure) }
            }
            if (permissionAdopted) {
                try {
                    when {
                        previousPermissions == null -> automation.adoptShellPermissionIdentity()
                        previousPermissions.isEmpty() -> automation.dropShellPermissionIdentity()
                        else -> automation.adoptShellPermissionIdentity(*previousPermissions.toTypedArray())
                    }
                } catch (failure: Throwable) { record(failure) }
            }
        }
        cleanupFailure?.let { failure ->
            if (primary == null) throw failure
            primary.addSuppressed(failure)
        }
    }
}

private suspend fun finishNativePairing(pipes: Array<ParcelFileDescriptor>, frames: MutableList<JSONObject>, bytes: ByteArrayOutputStream) {
    var failure: Throwable? = null
    fun record(problem: Throwable) {
        if (failure == null) failure = problem else failure.addSuppressed(problem)
    }
    try {
        try { pipes[1].close() } catch (problem: Throwable) { record(problem) }
        try {
            withTimeout(40.seconds) {
                while (pipes[0].readNativeFrame(frames, bytes) != null) { }
            }
            val errors = frames.filter { it.has("error") || it.has("cleanupErrors") }
            assertTrue(errors.joinToString("\n"), errors.isEmpty())
            val stopped = frames.lastOrNull { it.optString("event") == "stopped" }
            assertNotNull("The native pairing fixture must acknowledge cleanup before EOF", stopped)
            val original = stopped!!.getJSONObject("originalGlobals")
            val restored = stopped.getJSONObject("globals")
            for (key in listOf("development_settings_enabled", "adb_wifi_enabled", "adb_enabled")) {
                assertEquals(key, original.get(key), restored.get(key))
            }
        } catch (problem: Throwable) { record(problem) }
    } finally {
        for (pipe in pipes) {
            try { pipe.close() } catch (problem: Throwable) { record(problem) }
        }
    }
    failure?.let { throw it }
}

private suspend fun ParcelFileDescriptor.readNativeFrame(frames: MutableList<JSONObject>, bytes: ByteArrayOutputStream): JSONObject? = withContext(Dispatchers.IO) {
    val byte = ByteArray(1)
    val poll = StructPollfd().apply {
        fd = fileDescriptor
        events = (OsConstants.POLLIN or OsConstants.POLLHUP).toShort()
    }
    while (true) {
        currentCoroutineContext().ensureActive()
        if (Os.poll(arrayOf(poll), 100) == 0) continue
        if ((poll.revents.toInt() and OsConstants.POLLNVAL) != 0) throw IOException("The native pairing output closed unexpectedly.")
        if (Os.read(fileDescriptor, byte, 0, 1) == 0) {
            if (bytes.size() != 0) throw EOFException("The native pairing fixture closed inside a response.")
            return@withContext null
        }
        if (byte[0] == 10.toByte()) {
            val frame = JSONObject(bytes.toString(Charsets.UTF_8.name()))
            bytes.reset()
            frames.add(frame)
            return@withContext frame
        }
        bytes.write(byte[0].toInt())
        if (bytes.size() > 65536) throw IOException("The native pairing response exceeded 65536 bytes.")
    }
    null
}

suspend fun nativeFixtureResponse(automation: UiAutomation, command: String): JSONObject = withContext(Dispatchers.IO) {
    automation.executeShellCommand(command).use { descriptor ->
        withTimeout(5.seconds) {
            descriptor.readNativeFrame(mutableListOf(), ByteArrayOutputStream())
                ?: throw EOFException("The native fixture closed without a response.")
        }
    }
}
