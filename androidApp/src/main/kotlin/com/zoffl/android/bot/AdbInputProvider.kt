package com.zoffl.android.bot

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.zoffl.android.bot.gateway.device.AdbInputRecoveryStore
import com.zoffl.android.bot.stateful.device.AdbInputReply
import com.zoffl.android.bot.stateful.device.generation
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.isInputLeasesIdle
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

private data class InputRequestParams(
    val owner: String,
    val token: String,
    val packageName: String,
    val displayId: Int,
)

class AdbInputProvider(
    private val inputSession: AdbInputSession,
    private val recoveryStore: AdbInputRecoveryStore,
    private val dispatchers: AppDispatchers,
) : ContentProvider() {
    private val recoveryLock = Mutex()
    private val shellHandlers: Map<String, suspend (Bundle?) -> Bundle> = mapOf<String, suspend (Bundle?) -> Bundle>(
        "generation" to { _ -> generationBundle() },
        "prepare" to { extras -> handlePrepare(extras) },
        "clear" to { _ -> handleClear() },
        "recovery" to { _ -> handleRecovery() },
        "input" to { extras -> handleInput(extras) },
    )
    private val inputHandlers: Map<String, suspend (InputRequestParams, Bundle) -> AdbInputReply> =
        mapOf<String, suspend (InputRequestParams, Bundle) -> AdbInputReply>(
            "session" to { params, extras ->
                inputSession.acquireSession(
                    params.owner,
                    params.token,
                    params.packageName,
                    params.displayId,
                    extras.getLong("afterSession", -1L),
                )
            },
            "type" to { params, extras ->
                inputSession.typeText(
                    params.owner,
                    params.token,
                    params.packageName,
                    params.displayId,
                    extras.getLong("session", -1L),
                    stringExtra(extras, "value", ""),
                )
            },
            "editor-action" to { params, extras ->
                inputSession.performEditorAction(
                    params.owner,
                    params.token,
                    params.packageName,
                    params.displayId,
                    extras.getLong("session", -1L),
                )
            },
        )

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
        recoverKeyboardLocked()
    }

    private suspend fun recoverKeyboardLocked(): Bundle {
        if (!isInputLeasesIdle(inputSession.state.value.leases)) return Bundle()
        return recoverKeyboardFromStore()
    }

    private suspend fun recoverKeyboardFromStore(): Bundle {
        val current = recoveryStore.currentDefaultIme().getOrElse { return failure(it) }
        return recoverKeyboardWithCurrentIme(current)
    }

    private suspend fun recoverKeyboardWithCurrentIme(current: String?): Bundle {
        val saved = recoveryStore.read().getOrElse { return failure(it) }
        requestRecoveryIfEligible(current, saved.previous)
        return Bundle()
    }

    private fun requestRecoveryIfEligible(current: String?, previous: String) {
        if (!isInputLeasesIdle(inputSession.state.value.leases)) return
        requestRecoveryForMatchingIme(current, previous)
    }

    private fun requestRecoveryForMatchingIme(current: String?, previous: String) {
        if (shouldRecoverIme(current, previous)) inputSession.requestRecoveryIfIdle(previous)
    }

    private fun shouldRecoverIme(current: String?, previous: String): Boolean {
        if (current != recoveryStore.expectedImeComponent()) return false
        return isRecoverablePreviousIme(previous)
    }

    private fun isRecoverablePreviousIme(previous: String): Boolean {
        if (previous.isEmpty()) return false
        return previous != "null"
    }

    private suspend fun handleShellCall(method: String, extras: Bundle?): Bundle {
        val handler = shellHandlers[method] ?: return failure("Invalid input request.")
        return handler(extras)
    }

    private fun generationBundle(): Bundle = Bundle().apply {
        putLong("generation", inputSession.state.value.generation)
    }

    private suspend fun handlePrepare(extras: Bundle?): Bundle {
        if (extras == null) return failure("Missing input recovery.")
        recoveryStore.save(extras.getString("previous"), extras.getString("enabled")).handleFailure { return failure(it) }
        return Bundle()
    }

    private suspend fun handleClear(): Bundle {
        recoveryStore.clear().handleFailure { return failure(it) }
        return Bundle()
    }

    private suspend fun handleRecovery(): Bundle = when (val record = recoveryStore.read()) {
        is Result.Failure -> failure(record.error)
        is Result.Success -> Bundle().apply {
            putString("previous", record.value.previous)
            putString("enabled", record.value.enabled)
        }
    }

    private suspend fun handleInput(extras: Bundle?): Bundle {
        if (extras == null) return failure("Invalid input request.")
        return handleInputExtras(extras)
    }

    private suspend fun handleInputExtras(extras: Bundle): Bundle {
        val reply = dispatchInputOperation(extras) ?: return failure("Invalid input request.")
        return encodeReply(reply)
    }

    private suspend fun dispatchInputOperation(extras: Bundle): AdbInputReply? {
        val operation = extras.getString("operation") ?: return null
        return runInputHandler(operation, extras)
    }

    private suspend fun runInputHandler(operation: String, extras: Bundle): AdbInputReply? {
        val handler = inputHandlers[operation] ?: return null
        return handler(parseInputParams(extras), extras)
    }

    private fun parseInputParams(extras: Bundle): InputRequestParams = InputRequestParams(
        owner = stringExtra(extras, "inputOwner", ""),
        token = stringExtra(extras, "inputLease", ""),
        packageName = nullableStringExtra(extras, "package"),
        displayId = extras.getInt("displayId"),
    )

    private fun stringExtra(extras: Bundle, key: String, fallback: String): String =
        extras.getString(key, fallback).orEmpty()

    private fun nullableStringExtra(extras: Bundle, key: String): String =
        extras.getString(key).orEmpty()

    private fun encodeReply(reply: AdbInputReply): Bundle = Bundle().apply {
        putLong("generation", reply.generation)
        encodeReplyDetails(this, reply)
    }

    private fun encodeReplyDetails(bundle: Bundle, reply: AdbInputReply) {
        if (reply is AdbInputReply.Session) bundle.putLong("session", reply.session)
        else encodeFailureIfNeeded(bundle, reply)
    }

    private fun encodeFailureIfNeeded(bundle: Bundle, reply: AdbInputReply) {
        if (reply is AdbInputReply.Failed) encodeFailure(bundle, reply)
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
