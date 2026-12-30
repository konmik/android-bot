package com.zoffl.android.bot

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.zoffl.android.bot.gateway.device.AdbInputReply
import com.zoffl.android.bot.gateway.device.generation
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

private data class InputRequestParams(
    val owner: String,
    val token: String,
    val packageName: String,
    val displayId: Int,
)

class AdbInputProvider(
    private val inputSession: AdbInputSession,
    private val dispatchers: AppDispatchers,
) : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if ((method == "recover") and (Binder.getCallingUid() == Process.myUid())) {
            return runBlockingWithTimeout { recoverKeyboard() }
        }
        if (Binder.getCallingUid() != 2000) throw SecurityException("Only Android shell can control the input method.")
        return runBlockingWithTimeout { handleShellCall(method, extras) }
    }

    private fun runBlockingWithTimeout(block: suspend () -> Bundle): Bundle {
        if (Thread.currentThread().isInterrupted) return failure("Input action was interrupted.")
        return try {
            runBlocking(dispatchers.io) {
                runBoundedAction(block)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            failure("Input action was interrupted.")
        }
    }

    private suspend fun runBoundedAction(block: suspend () -> Bundle): Bundle =
        captureResult({ it.message ?: "Input action failed." }) {
            val result = withTimeoutOrNull(3.seconds) { block() }
            currentCoroutineContext().ensureActive()
            result ?: failure("Input action timed out.")
        }.getOrElse { failure(it) }

    private suspend fun recoverKeyboard(): Bundle {
        inputSession.recoverKeyboard().handleFailure { return failure(it) }
        return Bundle()
    }

    private suspend fun handleShellCall(method: String, extras: Bundle?): Bundle = when (method) {
        "generation" -> Bundle().apply { putLong("generation", inputSession.state.value.generation) }
        "prepare" -> saveRecoveryRecord(extras)
        "clear" -> clearRecoveryRecord()
        "recovery" -> readRecoveryRecord()
        "input" -> handleInput(extras)
        else -> failure("Invalid input request.")
    }

    private suspend fun saveRecoveryRecord(extras: Bundle?): Bundle {
        if (extras == null) return failure("Missing input recovery.")
        inputSession.saveRecovery(extras.getString("previous"), extras.getString("enabled")).handleFailure { return failure(it) }
        return Bundle()
    }

    private suspend fun clearRecoveryRecord(): Bundle {
        inputSession.clearRecovery().handleFailure { return failure(it) }
        return Bundle()
    }

    private suspend fun readRecoveryRecord(): Bundle = when (val record = inputSession.readRecovery()) {
        is Result.Failure -> failure(record.error)
        is Result.Success -> Bundle().apply {
            putString("previous", record.value.previous)
            putString("enabled", record.value.enabled)
        }
    }

    private suspend fun handleInput(extras: Bundle?): Bundle {
        val operation = extras?.getString("operation") ?: return failure("Invalid input request.")
        val reply = runInputHandler(operation, extras) ?: return failure("Invalid input request.")
        return encodeReply(reply)
    }

    private suspend fun runInputHandler(operation: String, extras: Bundle): AdbInputReply? {
        val params = parseInputParams(extras)
        return if (operation == "session") {
            acquireInputSession(params, extras)
        } else {
            runActiveInputOperation(operation, params, extras)
        }
    }

    private suspend fun acquireInputSession(params: InputRequestParams, extras: Bundle): AdbInputReply =
        inputSession.acquireSession(
            params.owner,
            params.token,
            params.packageName,
            params.displayId,
            extras.getLong("afterSession", -1L),
        )

    private suspend fun runActiveInputOperation(
        operation: String,
        params: InputRequestParams,
        extras: Bundle,
    ): AdbInputReply? {
        if (operation == "type") return typeInputText(params, extras)
        if (operation == "editor-action") return performInputEditorAction(params, extras)
        return null
    }

    private suspend fun typeInputText(params: InputRequestParams, extras: Bundle): AdbInputReply =
        inputSession.typeText(
            params.owner,
            params.token,
            params.packageName,
            params.displayId,
            extras.getLong("session", -1L),
            stringExtra(extras, "value"),
        )

    private suspend fun performInputEditorAction(params: InputRequestParams, extras: Bundle): AdbInputReply =
        inputSession.performEditorAction(
            params.owner,
            params.token,
            params.packageName,
            params.displayId,
            extras.getLong("session", -1L),
        )

    private fun parseInputParams(extras: Bundle): InputRequestParams = InputRequestParams(
        owner = stringExtra(extras, "inputOwner"),
        token = stringExtra(extras, "inputLease"),
        packageName = stringExtra(extras, "package"),
        displayId = extras.getInt("displayId"),
    )

    private fun stringExtra(extras: Bundle, key: String): String =
        extras.getString(key).orEmpty()

    private fun encodeReply(reply: AdbInputReply): Bundle = Bundle().apply {
        putLong("generation", reply.generation)
        when (reply) {
            is AdbInputReply.Session -> putLong("session", reply.session)
            is AdbInputReply.Failed -> encodeFailure(this, reply)
            is AdbInputReply.Performed -> Unit
        }
    }

    private fun encodeFailure(bundle: Bundle, reply: AdbInputReply.Failed) {
        bundle.putString("error", reply.error)
        putOptionalBoolean(bundle, "inputStarted", reply.inputStarted)
        putOptionalBoolean(bundle, "hasConnection", reply.hasConnection)
        putOptionalInt(bundle, "inputType", reply.inputType)
        putOptionalString(bundle, "package", reply.packageName)
        putOptionalInt(bundle, "displayId", reply.displayId)
    }

    private fun putOptionalBoolean(bundle: Bundle, key: String, value: Boolean?) {
        if (value != null) bundle.putBoolean(key, value)
    }

    private fun putOptionalInt(bundle: Bundle, key: String, value: Int?) {
        if (value != null) bundle.putInt(key, value)
    }

    private fun putOptionalString(bundle: Bundle, key: String, value: String?) {
        if (value != null) bundle.putString(key, value)
    }

    private fun failure(message: String) = Bundle().apply { putString("error", message) }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        throw UnsupportedOperationException()

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
