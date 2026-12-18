package com.zoffl.mybot.service.device

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.zoffl.mybot.gateway.device.AdbInputRecoveryStore
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputReply
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.stateful.device.isInputLeasesIdle
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

class AdbInputProvider(
    private val inputSession: AdbInputSession,
    private val inputLeases: AdbInputLeases,
    private val recoveryStore: AdbInputRecoveryStore,
    private val dispatchers: AppDispatchers,
) : ContentProvider() {
    private val recoveryLock = Mutex()

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method == "recover" && Binder.getCallingUid() == Process.myUid()) {
            return executeWithTimeout { recoverKeyboard() }
        }
        if (Binder.getCallingUid() != 2000) throw SecurityException("Only Android shell can control the input method.")
        return executeWithTimeout { handleShellCall(method, extras) }
    }

    private fun executeWithTimeout(block: suspend () -> Bundle): Bundle {
        if (Thread.currentThread().isInterrupted) return failure("Input action was interrupted.")
        return try {
            runBlocking(dispatchers.io) {
                try {
                    withTimeout(3.seconds) { block() }
                } catch (_: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    failure("Input action timed out.")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure(error.message ?: "Input action failed.")
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            failure("Input action was interrupted.")
        }
    }

    private suspend fun recoverKeyboard(): Bundle = recoveryLock.withLock {
        if (!isInputLeasesIdle(inputLeases.state.value)) return@withLock Bundle()
        val current = recoveryStore.currentDefaultIme().getOrElse { return@withLock failure(it) }
        val saved = recoveryStore.read().getOrElse { return@withLock failure(it) }
        if (!isInputLeasesIdle(inputLeases.state.value)) return@withLock Bundle()
        if (current == recoveryStore.expectedImeComponent() && saved.previous.isNotEmpty() && saved.previous != "null") {
            inputSession.requestRecovery(saved.previous)
        }
        Bundle()
    }

    private suspend fun handleShellCall(method: String, extras: Bundle?): Bundle {
        return when (method) {
            "generation" -> Bundle().apply { putLong("generation", inputSession.state.value.generation) }
            "prepare" -> {
                if (extras == null) return failure("Missing input recovery.")
                recoveryStore.save(extras.getString("previous"), extras.getString("enabled")).handleFailure { return failure(it) }
                Bundle()
            }
            "clear" -> {
                recoveryStore.clear().handleFailure { return failure(it) }
                Bundle()
            }
            "recovery" -> when (val record = recoveryStore.read()) {
                is Result.Failure -> failure(record.error)
                is Result.Success -> Bundle().apply {
                    putString("previous", record.value.previous)
                    putString("enabled", record.value.enabled)
                }
            }
            "input" -> {
                if (extras == null) return failure("Invalid input request.")
                val owner = extras.getString("inputOwner", "").orEmpty()
                val token = extras.getString("inputLease", "").orEmpty()
                val pkg = extras.getString("package").orEmpty()
                val displayId = extras.getInt("displayId")
                val reply = when (extras.getString("operation")) {
                    "session" -> inputSession.acquireSession(owner, token, pkg, displayId, extras.getLong("afterSession", -1L))
                    "type" -> inputSession.typeText(owner, token, pkg, displayId, extras.getLong("session", -1L), extras.getString("value", "").orEmpty())
                    "editor-action" -> inputSession.performEditorAction(owner, token, pkg, displayId, extras.getLong("session", -1L))
                    else -> return failure("Invalid input request.")
                }
                encodeReply(reply)
            }
            else -> failure("Invalid input request.")
        }
    }

    private fun encodeReply(reply: AdbInputReply): Bundle = Bundle().apply {
        putLong("generation", reply.generation)
        when (reply) {
            is AdbInputReply.Session -> putLong("session", reply.session)
            is AdbInputReply.Performed -> Unit
            is AdbInputReply.Failed -> {
                putString("error", reply.error)
                reply.inputStarted?.let { putBoolean("inputStarted", it) }
                reply.hasConnection?.let { putBoolean("hasConnection", it) }
                reply.inputType?.let { putInt("inputType", it) }
                reply.packageName?.let { putString("package", it) }
                reply.displayId?.let { putInt("displayId", it) }
            }
        }
    }

    private fun failure(message: String) = Bundle().apply { putString("error", message) }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        throw UnsupportedOperationException()

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
